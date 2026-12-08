package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;

import groom.backend.application.coupon.strategy.CouponIssueResult.Status;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

// Redis 장애 동안 DB 경로가 발급한 사용자를, Redis 가 돌아온 뒤 게이트가 접수하기 전에 반영하는지 본다 (실 PostgreSQL + Redis 필요)
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("쿠폰 DB 경로 발급분의 Redis 반영")
class CouponBypassReflectionTest {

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
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
        breaker = circuitBreakerRegistry.circuitBreaker("redis-coupon");
        breaker.reset();
    }

    @AfterEach
    void tearDown() {
        breaker.reset();
        fixture.cleanup();
    }

    // 회로가 열린 동안의 접수는 DB 경로다
    private void issueWhileRedisIsDown(Long couponId, Long... userIds) {
        breaker.transitionToOpenState();
        for (Long userId : userIds) {
            assertThat(service.enqueue(couponId, userId).status()).isEqualTo(Status.SUCCESS);
        }
        breaker.reset();
    }

    @Test
    @DisplayName("복귀 뒤 첫 접수부터 DB 경로 발급분이 명단과 재고에 있다 - 받은 사용자는 중복, 남은 수량만 접수, 그 뒤는 품절")
    void enqueue_복귀_뒤에는_DB_경로_발급분을_반영한_뒤_판정한다() {
        Long couponId = fixture.coupon(3);
        stockRepository.initStock(couponId, 3L);
        List<Long> users = fixture.users(4);
        issueWhileRedisIsDown(couponId, users.get(0), users.get(1));

        assertThat(service.enqueue(couponId, users.get(0)).status()).as("DB 경로로 이미 받은 사용자").isEqualTo(Status.ALREADY_ISSUED);
        assertThat(service.enqueue(couponId, users.get(2)).status()).as("남은 1개").isEqualTo(Status.ACCEPTED);
        assertThat(service.enqueue(couponId, users.get(3)).status()).as("DB 에 자리가 없는 접수").isEqualTo(Status.SOLD_OUT);
        assertThat(stockRepository.getStock(couponId)).isZero();
        assertThat(stockRepository.countIssuedUsers(couponId)).isEqualTo(3L);
    }

    @Test
    @DisplayName("재고 키가 없는 동안의 표시는 남는다 - 키가 선 뒤의 접수가 반영하고 판정한다(복구가 세는 중에 커밋된 발급)")
    void enqueue_키가_없던_발급분은_키가_선_뒤에_반영한다() {
        Long couponId = fixture.coupon(3);
        List<Long> users = fixture.users(2);
        issueWhileRedisIsDown(couponId, users.get(0));
        assertThat(service.enqueue(couponId, users.get(1)).status()).isEqualTo(Status.UNAVAILABLE);
        // 그 발급 행이 커밋되기 전에 센 복구가 수량 그대로 심은 상태
        stockRepository.initStock(couponId, 3L);

        assertThat(service.enqueue(couponId, users.get(0)).status()).isEqualTo(Status.ALREADY_ISSUED);
        assertThat(stockRepository.getStock(couponId)).isEqualTo(2L);
    }

    @Test
    @DisplayName("재고 키가 없으면 반영이 키를 만들지 않는다 - 복원은 DB 로 다시 세우는 복구의 일이다")
    void enqueue_재고_키가_없으면_반영하지_않는다() {
        Long couponId = fixture.coupon(3);
        List<Long> users = fixture.users(2);
        issueWhileRedisIsDown(couponId, users.get(0));

        assertThat(service.enqueue(couponId, users.get(1)).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(stockRepository.getStock(couponId)).isNull();
    }
}
