package groom.backend.application.coupon;

import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.application.coupon.event.CouponIssueRequestEvent;
import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.common.exception.ErrorCode;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.errors.ClusterAuthorizationException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.springframework.kafka.core.KafkaProducerException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * 쿠폰 kafka 접수 - 게이트({@link CouponAsyncIssueService#reserve})를 통과한 요청을 couponId 키로 토픽에 싣는다
 *
 * <p>요청 스레드는 브로커의 답을 기다리지 않는다. 발행 실패는 세 갈래다
 * <ul>
 *   <li>{@code send} 가 던진다 - 예약을 되돌리고 WAITING 을 지운 뒤 503 으로 답한다. 메타데이터 대기가 max.block.ms 를 넘으면
 *       클라이언트는 실패한 future 를 주고, {@code KafkaTemplate} 이 이미 실패한 future 를 보고 던진다
 *       (CouponKafkaSendFailureShapeTest). 이때 레코드는 보내진 적이 없다</li>
 *   <li>비동기 실패 중 레코드가 로그에 없음이 원인으로 확정되는 것(크기 초과 · 잘못된 토픽 · 토픽/클러스터 권한 · 직렬화) -
 *       예약을 되돌리고 FAILED 로 남긴다</li>
 *   <li>그 밖의 모든 비동기 실패(시간 초과, 순서 번호 오류, 펜싱된 프로듀서 등) - <b>브로커가 기록했을 수 있다.</b> 재시도 불가
 *       오류라도 기록되지 않았다는 뜻은 아니다. 되돌리면 컨슈머가 저장한 자리가 한 번 더 팔린다. 같은 requestId 로 한 번 다시 보내고,
 *       그래도 모르면 되돌리지 않고 대조 대상으로 표시한다. 대기 중인 요청은 대기 상한 뒤 직접 넣고, 남은 예약은 종료 쿠폰의
 *       고아 예약 회수가 정리한다</li>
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
        if (!resent && neverWritten(error)) {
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

    // 로그에 없음을 증명하는 원인만 true. 모르면 되돌리지 않는 쪽이다 - 되돌린 재고는 초과 발급이 되고, 되돌리지 않은 재고는
    // 대조가 메우는 미달 발급이다
    private static boolean neverWritten(Throwable error) {
        Throwable cause = error;
        while (cause instanceof KafkaProducerException || cause instanceof ExecutionException
                || cause instanceof CompletionException) {
            cause = cause.getCause();
        }
        return cause instanceof RecordTooLargeException || cause instanceof InvalidTopicException
                || cause instanceof TopicAuthorizationException || cause instanceof ClusterAuthorizationException
                || cause instanceof SerializationException;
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
