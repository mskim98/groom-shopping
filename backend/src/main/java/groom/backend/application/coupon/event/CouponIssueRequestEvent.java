package groom.backend.application.coupon.event;

/**
 * coupon-issue-requests 토픽의 값. 게이트(재고 차감 · 발급자 명단)를 이미 통과한 요청이다
 * 레코드 키는 couponId 라 한 쿠폰의 요청은 한 파티션에 쌓이고 한 컨슈머가 저장한다
 */
public record CouponIssueRequestEvent(String requestId, Long couponId, Long userId) {
}
