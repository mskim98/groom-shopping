package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

// 실행 중에 쿠폰 키가 사라지면 /actuator/health 호출 없이 DB 발급 이력으로 되세우는지 본다 (실 PostgreSQL + Redis 필요)
// 짧은 주기의 검사가 다른 시험의 "키 없음" 전제를 지우지 않게 이 컨텍스트는 시험 뒤에 닫는다
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = "coupon.recovery.check-ms=200")
@DirtiesContext
@DisplayName("쿠폰 재고 키 자동 복구")
class CouponStockAutoRecoveryTest {

    @Autowired
    private CouponAsyncIssueService service;
    @Autowired
    private CouponStockRedisRepository stockRepository;
    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private CouponRepository couponRepository;
    @Autowired
    private CouponIssueRepository couponIssueRepository;
    @Autowired
    private SpringDataUserRepository userRepository;

    private CouponStreamFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
    }

    @AfterEach
    void tearDown() {
        circuitBreakerRegistry.circuitBreaker("redis-coupon").reset();
        fixture.cleanup();
    }

    @Test
    @DisplayName("재고 · 발급자 키를 지우면 health 호출 없이 quantity − DB 발급 수와 발급자 명단이 다시 선다")
    void 키가_사라지면_스스로_되세운다() {
        Long couponId = fixture.coupon(5);
        List<Long> users = fixture.users(2);
        // 키를 먼저 심는다 - 없으면 200ms 검사가 아래 발급 도중에 복구를 돌린다
        stockRepository.initStock(couponId, 5L);
        circuitBreakerRegistry.circuitBreaker("redis-coupon").transitionToOpenState();
        users.forEach(userId -> service.enqueue(couponId, userId));
        circuitBreakerRegistry.circuitBreaker("redis-coupon").reset();
        redis.delete(List.of(CouponStockRedisRepository.stockKey(couponId), CouponStockRedisRepository.issuedUsersKey(couponId)));

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(stockRepository.getStock(couponId)).isEqualTo(3L);
            assertThat(stockRepository.countIssuedUsers(couponId)).isEqualTo(2L);
        });
    }
}
