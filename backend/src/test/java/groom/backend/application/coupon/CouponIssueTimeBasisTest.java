package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;

import groom.backend.application.coupon.strategy.DbLockIssueStrategy;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 발급 행의 created_at · deleted_at 은 어느 경로가 넣었든 같은 기준으로 저장한다 (실 PostgreSQL + Redis 필요)
 *
 * <p>컨테이너의 JVM 은 UTC 이고 JPA 는 hibernate.jdbc.time_zone(Asia/Seoul)로 저장한다. 개발 장비의 JVM 은 Asia/Seoul 이라
 * 두 기준이 겹쳐 어긋남이 보이지 않으므로, 이 시험은 JVM 기본 시간대를 UTC 로 둔다
 */
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("쿠폰 발급 시각의 저장 기준 - DB 경로와 컨슈머 경로")
class CouponIssueTimeBasisTest {

    @Autowired
    private DbLockIssueStrategy dbPath;
    @Autowired
    private CouponIssueService issueService;
    @Autowired
    private CouponIssueBatchWriter consumerPath;
    @Autowired
    private CouponRepository couponRepository;
    @Autowired
    private CouponIssueRepository couponIssueRepository;
    @Autowired
    private SpringDataUserRepository userRepository;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private JdbcTemplate jdbc;

    private TimeZone original;
    private CouponStreamFixture fixture;

    @BeforeEach
    void setUp() {
        original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
    }

    @AfterEach
    void tearDown() {
        TimeZone.setDefault(original);
        fixture.cleanup();
    }

    @Test
    @DisplayName("같은 때에 두 경로가 넣은 행은 저장된 created_at 이 같고, JPA 로 읽으면 지금 시각이다")
    void createdAt_두_경로가_같은_기준으로_저장한다() {
        Long couponId = fixture.coupon(10);
        List<Long> users = fixture.users(2);

        dbPath.issueFor(couponId, users.get(0));
        consumerPath.insertAll(couponId, Map.of(users.get(1), "time-basis-" + users.get(1)));

        // 변환 없이 열에 담긴 값 그대로
        assertThat(Duration.between(stored("created_at", couponId, users.get(0)), stored("created_at", couponId, users.get(1))).abs())
                .as("두 행에 저장된 created_at 의 차이").isLessThan(Duration.ofMinutes(1));
        LocalDateTime read = couponIssueRepository.findByCouponIdAndUserId(couponId, users.get(1)).orElseThrow().getCreatedAt();
        assertThat(Duration.between(read, LocalDateTime.now()).abs())
                .as("컨슈머 경로 행을 JPA 로 읽은 시각과 지금의 차이").isLessThan(Duration.ofMinutes(1));
    }

    @Test
    @DisplayName("만료 시각(deleted_at)은 두 경로와 되돌리기가 모두 만료일 0시(Asia/Seoul)로 저장한다")
    void deletedAt_만료일_0시로_저장한다() {
        Long couponId = fixture.coupon(10);
        List<Long> users = fixture.users(2);
        LocalDateTime midnight = couponRepository.findById(couponId).orElseThrow().getExpireDate().atStartOfDay();

        dbPath.issueFor(couponId, users.get(0));
        consumerPath.insertAll(couponId, Map.of(users.get(1), "time-basis-" + users.get(1)));

        assertThat(stored("deleted_at", couponId, users.get(0))).as("DB 경로가 저장한 만료 시각").isEqualTo(midnight);
        assertThat(stored("deleted_at", couponId, users.get(1))).as("컨슈머 경로가 저장한 만료 시각").isEqualTo(midnight);

        // 사용했다가 결제 취소로 되돌려도 같은 값
        Long issueId = couponIssueRepository.findByCouponIdAndUserId(couponId, users.get(0)).orElseThrow().getId();
        issueService.consumeOnApproval(issueId, users.get(0));
        issueService.returnOnCancel(issueId, users.get(0));
        assertThat(stored("deleted_at", couponId, users.get(0))).as("되돌린 뒤의 만료 시각").isEqualTo(midnight);
    }

    private LocalDateTime stored(String column, Long couponId, Long userId) {
        return LocalDateTime.parse(jdbc.queryForObject(
                "SELECT to_char(" + column + ", 'YYYY-MM-DD\"T\"HH24:MI:SS') FROM coupon_issue WHERE coupon_id = ? AND user_id = ?",
                String.class, couponId, userId));
    }
}
