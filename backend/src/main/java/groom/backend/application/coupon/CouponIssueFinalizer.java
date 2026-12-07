package groom.backend.application.coupon;

import groom.backend.application.coupon.CouponIssueBatchWriter.InsertOutcome;
import groom.backend.common.exception.ErrorCode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 접수된 요청의 확정 - 스트림 컨슈머와 kafka 컨슈머가 함께 쓴다
 *
 * <p>한 쿠폰의 요청들을 한 트랜잭션으로 저장하고({@link CouponIssueBatchWriter}), <b>커밋 뒤에</b> 최종 상태 · 완료 신호 ·
 * 내 쿠폰 캐시 비움을 낸다. 어느 단계가 던지든 호출부는 읽은 위치(ack · offset)를 넘기지 않아 같은 요청이 다시 오고,
 * request_id 비교가 재전달을 흡수한다
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CouponIssueFinalizer {

    private final CouponIssueBatchWriter batchWriter;
    private final CouponStockRedisRepository stockRepository;
    private final CouponIssueSignal signal;
    private final MyCouponCacheEvictor myCouponCacheEvictor;
    private final CouponRedisLatency latency;

    public record Request(Long userId, String requestId) {
    }

    /**
     * @param requests 한 쿠폰의 요청들, 도착 순서
     * @throws RuntimeException 저장이나 상태 기록이 실패하면 그대로 던진다
     */
    public void confirm(Long couponId, List<Request> requests) {
        // 한 사용자에 항목이 둘이면 앞의 것만 넣는다. 뒤의 것은 소유하지 못해 아래에서 진짜 중복으로 떨어진다
        Map<Long, String> requestIdByUser = new LinkedHashMap<>();
        for (Request request : requests) {
            requestIdByUser.putIfAbsent(request.userId(), request.requestId());
        }
        InsertOutcome outcome = batchWriter.insertAll(couponId, requestIdByUser);

        // 여기부터 커밋이 끝났다. 아래 단계가 실패해도 재전달되고, 재전달은 멱등이다
        Map<String, String> statuses = new LinkedHashMap<>();
        List<Long> insertedUsers = new ArrayList<>();
        for (Request request : requests) {
            Long userId = request.userId();
            String requestId = request.requestId();
            if (!outcome.couponUsable()) {
                // 자리를 배정받았는데 쿠폰이 끝났거나 사라졌다. 되돌리지 않으면 아무도 못 받는 수량이 된다
                stockRepository.rollbackIssue(couponId, userId);
                statuses.put(requestId, CouponIssueStatus.FAILED_PREFIX + ErrorCode.COUPON_NOT_FOUND.name());
            } else if (outcome.owned().contains(requestId)) {
                statuses.put(requestId, CouponIssueStatus.SUCCESS);
                insertedUsers.add(userId);
            } else if (outcome.soldOut().contains(requestId)) {
                // DB 경로와 섞여 Redis 재고가 실제보다 많았다. 자리와 명단을 되돌려 뒤 요청이 판정하게 한다
                stockRepository.rollbackIssue(couponId, userId);
                statuses.put(requestId, CouponIssueStatus.FAILED_PREFIX + ErrorCode.COUPON_OUT_OF_STOCK.name());
            } else {
                // 다른 요청이 이미 그 쿠폰의 행을 갖고 있다 = 진짜 중복이다
                // 같은 requestId 의 행이면 owned 에 들어와 여기 오지 않는다 - 재전달에서 재고를 되돌리면 +1 씩 부푼다
                // 발급자 명단에서는 빼지 않는다 - 빼면 게이트가 그를 다시 통과시켜 같은 실패를 반복한다
                stockRepository.rollbackStockOnly(couponId);
                log.warn("[COUPON_DUPLICATE_BLOCKED_BY_DB] couponId={}, userId={}", couponId, userId);
                statuses.put(requestId, CouponIssueStatus.FAILED_PREFIX + ErrorCode.COUPON_ALREADY_ISSUED.name());
            }
        }
        announce(statuses, insertedUsers);
    }

    /**
     * 확정 결과를 알린다. 상태 키를 쓴 뒤 신호를 낸다 - 기다리는 요청이 신호를 받고 곧바로 키를 읽어도 서 있다
     * 신호를 못 내도 기다리는 요청은 재확인 때 상태 키로 깬다
     */
    public void announce(Map<String, String> statuses, List<Long> committedUsers) {
        latency.timed("consumer_status_write", "PIPELINE SET coupon-status", 0L, () -> stockRepository.setStatuses(statuses));
        signal.publish(statuses);
        committedUsers.forEach(myCouponCacheEvictor::evict);
    }
}
