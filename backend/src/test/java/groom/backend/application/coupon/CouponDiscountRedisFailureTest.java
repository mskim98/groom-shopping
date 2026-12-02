package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import groom.backend.domain.coupon.model.entity.Coupon;
import groom.backend.domain.coupon.model.entity.CouponIssue;
import groom.backend.domain.coupon.model.enums.CouponType;
import groom.backend.domain.coupon.policy.DiscountAmountMinCostSinglePolicy;
import groom.backend.domain.coupon.policy.DiscountAmountMultiPolicy;
import groom.backend.domain.coupon.policy.DiscountPercentMaximumDiscountSinglePolicy;
import groom.backend.domain.coupon.policy.DiscountPercentMultiPolicy;
import groom.backend.domain.coupon.policy.DiscountPolicyFactory;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.coupon.dto.response.CouponIssueResponse;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * 할인 계산의 쿠폰 캐시(Redis MGET)가 끊겨도 주문이 실패하지 않고 DB 에서 쿠폰을 읽는다 (Redis 는 가짜)
 */
@DisplayName("할인 계산 - 쿠폰 캐시 Redis 장애")
class CouponDiscountRedisFailureTest {

    @Test
    @DisplayName("MGET 이 연결 실패를 던지면 DB 에서 읽어 할인을 계산한다")
    void redisDown_fallsBackToDb() {
        CouponRepository couponRepository = mock(CouponRepository.class);
        CouponIssueRepository issueRepository = mock(CouponIssueRepository.class);
        @SuppressWarnings("unchecked")
        RedisTemplate<String, CouponIssueResponse> cache = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, CouponIssueResponse> ops = mock(ValueOperations.class);
        given(cache.opsForValue()).willReturn(ops);
        given(ops.multiGet(anyList())).willThrow(new RedisConnectionFailureException("Unable to connect to Redis"));

        Coupon coupon = Coupon.builder().id(7L).name("정액").quantity(10L).amount(1000)
                .type(CouponType.DISCOUNT).expireDate(LocalDate.now().plusDays(30)).build();
        CouponIssue issue = CouponIssue.builder().id(11L).coupon(coupon).userId(3L).isActive(true)
                .createdAt(LocalDateTime.now())
                .deletedAt(LocalDateTime.of(coupon.getExpireDate(), LocalTime.MIN)).build();
        given(issueRepository.findAllById(List.of(11L))).willReturn(List.of(issue));

        DiscountPolicyFactory factory = new DiscountPolicyFactory(new DiscountAmountMultiPolicy(),
                new DiscountPercentMultiPolicy(), new DiscountAmountMinCostSinglePolicy(),
                new DiscountPercentMaximumDiscountSinglePolicy());
        CouponIssueService service = new CouponIssueService(couponRepository, issueRepository, factory,
                mock(CacheManager.class), cache);

        assertThat(service.calculateDiscount(11L, 3L, 10000)).isEqualTo(1000);
    }
}
