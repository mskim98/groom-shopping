package groom.backend.application.coupon.strategy;

import groom.backend.application.coupon.CouponIssueWaitService;
import groom.backend.application.coupon.CouponKafkaAcceptService;
import groom.backend.domain.auth.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 기본 발급 방식 - 판정(선점)은 Redis 에서 하고 저장은 couponId 를 키로 한 Kafka 토픽 뒤에서 하며, 응답은 확정까지 기다려 동기로 돌려준다
 *
 * <p>stream 방식과의 차이는 요청이 실리는 곳이다. 한 쿠폰의 요청은 한 파티션에 쌓여 한 컨슈머가 저장하므로,
 * 같은 쿠폰의 INSERT 를 두고 컨슈머끼리 쿠폰 행 잠금을 다투지 않는다. Redis 가 끊기면 접수가 DB 경로로 대신 발급한다
 */
@Component
@RequiredArgsConstructor
public class KafkaIssueStrategy implements CouponIssueStrategy {

    private final CouponKafkaAcceptService kafkaAcceptService;
    private final CouponIssueWaitService waitService;

    @Override
    public String name() {
        return "kafka";
    }

    /** 기다리지 않는 접수. 비동기 발급 엔드포인트가 쓴다 */
    public CouponIssueResult accept(Long couponId, Long userId) {
        return kafkaAcceptService.enqueue(couponId, userId);
    }

    @Override
    public CouponIssueResult issue(Long couponId, User user) {
        CouponIssueResult accepted = accept(couponId, user.getId());
        if (accepted.status() != CouponIssueResult.Status.ACCEPTED) {
            return accepted;
        }
        return waitService.awaitFinal(couponId, user.getId(), accepted.requestId());
    }
}
