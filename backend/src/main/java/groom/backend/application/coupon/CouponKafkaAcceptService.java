package groom.backend.application.coupon;

import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.application.coupon.event.CouponIssueRequestEvent;
import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.common.exception.ErrorCode;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.errors.RetriableException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * 쿠폰 kafka 접수 - 게이트({@link CouponAsyncIssueService#reserve})를 통과한 요청을 couponId 키로 토픽에 싣는다
 *
 * <p>요청 스레드는 브로커의 답을 기다리지 않는다. 발행 실패는 세 갈래다
 * <ul>
 *   <li>{@code send} 가 던진다(메타데이터 · 버퍼 대기 max.block.ms 초과 등) - 레코드가 어디에도 없다.
 *       예약을 되돌리고 WAITING 을 지운 뒤 503 으로 답한다</li>
 *   <li>브로커의 확정 거절(레코드 크기 초과 등) - 브로커에 없다. 예약을 되돌리고 FAILED 로 남긴다</li>
 *   <li>시간 초과 같은 재시도 가능 오류 - <b>브로커가 기록하고 응답만 유실됐을 수 있다.</b> 되돌리면 컨슈머가 저장한 자리가
 *       한 번 더 팔린다. 같은 requestId 로 한 번 다시 보내고, 그래도 모르면 되돌리지 않고 대조 대상으로 표시한다. 대기 중인 요청은
 *       대기 상한 뒤 직접 넣고, 남은 예약은 종료 쿠폰의 고아 예약 회수가 정리한다</li>
 * </ul>
 */
@Slf4j
@Service
public class CouponKafkaAcceptService {

    public static final String REQUEST_TOPIC = "coupon-issue-requests";
    public static final String CONSUMER_GROUP = "coupon-issue-group";

    private final CouponAsyncIssueService asyncIssueService;
    private final KafkaTemplate<String, String> couponIssueKafkaTemplate;
    private final ObjectMapper objectMapper;
    private final CouponStockRedisRepository stockRepository;
    private final CouponIssueSignal signal;

    // 실패 처리와 재전송 전용. 콜백은 프로듀서 I/O 스레드에서 돌므로 그 스레드에서 send · Redis 를 부르지 않는다
    private final ExecutorService failureExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public CouponKafkaAcceptService(CouponAsyncIssueService asyncIssueService,
                                    KafkaTemplate<String, String> couponIssueKafkaTemplate, ObjectMapper objectMapper,
                                    CouponStockRedisRepository stockRepository, CouponIssueSignal signal) {
        this.asyncIssueService = asyncIssueService;
        this.couponIssueKafkaTemplate = couponIssueKafkaTemplate;
        this.objectMapper = objectMapper;
        this.stockRepository = stockRepository;
        this.signal = signal;
    }

    private record Request(String requestId, Long couponId, Long userId, String payload) {
    }

    /**
     * @return 게이트의 거절 · DB 경로 결과는 그대로, 통과해 발행했으면 ACCEPTED, 발행이 던졌으면 UNAVAILABLE
     */
    public CouponIssueResult enqueue(Long couponId, Long userId) {
        CouponIssueResult gate = asyncIssueService.reserve(couponId, userId);
        if (gate.status() != CouponIssueResult.Status.ACCEPTED) {
            return gate;
        }
        String requestId = gate.requestId();
        try {
            String payload = objectMapper.writeValueAsString(new CouponIssueRequestEvent(requestId, couponId, userId));
            publish(new Request(requestId, couponId, userId, payload), false);
        } catch (Exception e) {
            // 첫 전송이 동기로 던졌다 - 아무것도 실리지 않았으므로 되돌려도 안전하다
            log.error("[COUPON_PUBLISH_FAILED] couponId={}, userId={}, error={}", couponId, userId, e.toString());
            release(couponId, userId);
            quietly(requestId, () -> stockRepository.deleteStatus(requestId));
            return CouponIssueResult.unavailable();
        }
        return gate;
    }

    private void publish(Request request, boolean resent) {
        couponIssueKafkaTemplate.send(REQUEST_TOPIC, request.couponId().toString(), request.payload())
                .whenComplete((sent, error) -> {
                    if (error != null) {
                        failureExecutor.execute(() -> onFailure(request, error, resent));
                    }
                });
    }

    private void onFailure(Request request, Throwable error, boolean resent) {
        if (!resent && !outcomeUnknown(error)) {
            log.error("[COUPON_PUBLISH_REJECTED] requestId={}, couponId={}, userId={}, error={}",
                    request.requestId(), request.couponId(), request.userId(), error.toString());
            release(request.couponId(), request.userId());
            Map<String, String> failed =
                    Map.of(request.requestId(), CouponIssueStatus.FAILED_PREFIX + ErrorCode.SERVER_ERROR.name());
            quietly(request.requestId(), () -> {
                stockRepository.setStatuses(failed);
                signal.publish(failed);
            });
            return;
        }
        if (!resent) {
            log.warn("[COUPON_PUBLISH_OUTCOME_UNKNOWN] requestId={}, couponId={}, error={} - 같은 requestId 로 다시 보낸다",
                    request.requestId(), request.couponId(), error.toString());
            try {
                publish(request, true);
                return;
            } catch (Exception e) {
                // 앞 전송이 브로커에 있을 수 있으므로 여기서 던져도 되돌리지 않는다
                error = e;
            }
        }
        // 다시 보낸 것이 거절돼도 같다 - 앞 전송이 브로커에 있을 수 있다
        log.error("[COUPON_PUBLISH_UNCERTAIN] requestId={}, couponId={}, userId={}, error={} - 예약을 되돌리지 않고 대조 대상으로 표시한다",
                request.requestId(), request.couponId(), request.userId(), error.toString());
        try {
            stockRepository.markPublishUncertain(request.requestId(), request.couponId(), request.userId());
        } catch (RuntimeException e) {
            // 표시마저 못 남겼다. 종료 쿠폰의 고아 예약 회수가 마지막 안전망이다
            log.error("[COUPON_PUBLISH_UNCERTAIN_MARK_FAILED] requestId={}, error={}", request.requestId(), e.toString());
        }
    }

    // 알 수 없으면 되돌리지 않는 쪽이다 - 되돌린 재고는 초과 발급이 되고, 되돌리지 않은 재고는 대조가 메우는 미달 발급이다
    private static boolean outcomeUnknown(Throwable error) {
        for (Throwable t = error; t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof RetriableException || t instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
        }
        return false;
    }

    private void release(Long couponId, Long userId) {
        try {
            stockRepository.rollbackIssue(couponId, userId);
        } catch (RuntimeException e) {
            // 못 돌려놓은 자리는 복구가 quantity − DB 발급 수로 다시 세울 때 반영된다
            log.error("[COUPON_RELEASE_FAILED] couponId={}, userId={}, error={}", couponId, userId, e.toString());
        }
    }

    private void quietly(String requestId, Runnable statusWrite) {
        try {
            statusWrite.run();
        } catch (RuntimeException e) {
            log.error("[COUPON_FAILED_STATUS_WRITE_FAILED] requestId={}, error={}", requestId, e.toString());
        }
    }

    @PreDestroy
    void shutdown() {
        failureExecutor.shutdown();
    }
}
