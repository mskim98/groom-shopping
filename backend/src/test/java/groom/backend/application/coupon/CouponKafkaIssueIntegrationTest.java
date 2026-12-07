package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.application.coupon.strategy.CouponIssueStrategySelector;
import groom.backend.domain.auth.entity.User;
import groom.backend.domain.auth.enums.Grade;
import groom.backend.domain.auth.enums.Role;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.infrastructure.coupon.CouponKafkaConsumer;
import groom.backend.infrastructure.coupon.CouponStreamConsumer;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.test.annotation.DirtiesContext;

/**
 * 기본 전략(kafka)으로 발급 진입점에서 확정까지 (실 PostgreSQL + Redis + Kafka 필요)
 *
 * <p>리스너를 켠 컨텍스트는 클래스가 끝나면 닫는다 - 캐시에 남으면 다른 시험이 싣는 레코드를 이 리스너가 읽는다.
 * 스트림 컨슈머도 켜 두고(enabled=true) kafka 전략에서는 돌지 않는 것을 함께 본다
 */
@SpringBootTest(properties = {"coupon.issue.kafka.enabled=true", "coupon.issue.stream.enabled=true"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("쿠폰 kafka 발급 통합")
class CouponKafkaIssueIntegrationTest {

    @Autowired
    private CouponIssueStrategySelector selector;
    @Autowired
    private KafkaListenerEndpointRegistry registry;
    @Autowired
    private CouponStreamConsumer streamConsumer;
    @Autowired
    private CouponIssueWaiters waiters;
    @Autowired
    private CouponStockRedisRepository stockRepository;
    @Autowired
    private CouponRepository couponRepository;
    @Autowired
    private CouponIssueRepository couponIssueRepository;
    @Autowired
    private SpringDataUserRepository userRepository;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private KafkaTemplate<String, String> couponIssueKafkaTemplate;
    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;
    @Value("${coupon.issue.kafka.partitions:4}")
    private int partitions;

    private CouponStreamFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
        MessageListenerContainer container = registry.getListenerContainer(CouponKafkaConsumer.LISTENER_ID);
        // 배정 전에 요청을 보내면 대기 상한 뒤 요청 스레드가 직접 넣어 Kafka 를 거치지 않고도 통과한다
        ContainerTestUtils.waitForAssignment(container, partitions);
        CouponStreamFixture.awaitSubscription(redis, waiters);
    }

    @AfterEach
    void tearDown() {
        fixture.cleanup();
    }

    private List<CouponIssueResult> issueAtOnce(Long couponId, List<Long> userIds) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<CouponIssueResult>> futures = userIds.stream().map(id -> pool.submit(() -> {
                start.await();
                return selector.current().issue(couponId,
                        new User(id, "kafka-" + id + "@test.com", "pw", "카프카시험", Role.ROLE_USER, Grade.BRONZE, null, null));
            })).toList();
            start.countDown();
            List<CouponIssueResult> results = new ArrayList<>();
            for (Future<CouponIssueResult> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private double fallbacks() {
        return meters.counter("coupon.issue.wake", "source", "fallback").count();
    }

    @Test
    @DisplayName("수량 50 에 200 명이 동시에 요청하면 SUCCESS 50 · 품절 150 이고 행 50 · 재고 0 이며 접수된 요청은 컨슈머의 확정으로 답을 받는다")
    void issue_수량만큼만_발급한다() throws Exception {
        assertThat(selector.currentName()).isEqualTo("kafka");
        assertThat(registry.getListenerContainer(CouponKafkaConsumer.LISTENER_ID).isRunning()).isTrue();
        assertThat(streamConsumer.isRunning()).as("kafka 전략에서 스트림 컨슈머").isFalse();
        Long couponId = fixture.coupon(50);
        stockRepository.initStock(couponId, 50L);
        double fallbacksBefore = fallbacks();

        List<CouponIssueResult> results = issueAtOnce(couponId, fixture.users(200));

        assertThat(results).filteredOn(r -> r.status() == CouponIssueResult.Status.SUCCESS).hasSize(50)
                .allSatisfy(r -> assertThat(r.couponIssueId()).isNotNull());
        assertThat(results).filteredOn(r -> r.status() == CouponIssueResult.Status.SOLD_OUT).hasSize(150);
        assertThat(couponIssueRepository.countByCoupon_Id(couponId)).isEqualTo(50L);
        assertThat(stockRepository.getStock(couponId)).isZero();
        assertThat(fallbacks() - fallbacksBefore).as("컨슈머 대신 요청 스레드가 넣은 수").isZero();
    }

    @Test
    @DisplayName("저장이 계속 던지는 요청은 재시도를 다 쓴 뒤 DLQ 에 남고 예약을 되돌려 FAILED 가 된다")
    void consume_계속_실패하는_요청은_마감한다() {
        Long couponId = fixture.coupon(10);
        stockRepository.initStock(couponId, 10L);
        // 없는 사용자라 INSERT 가 외래 키 위반으로 매번 던진다
        long ghost = Long.MAX_VALUE - couponId;
        String requestId = fixture.requestId();
        stockRepository.reserve(couponId, ghost, requestId);

        try (CouponKafkaTopicTail dlq = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-dlq")) {
            couponIssueKafkaTemplate.send("coupon-issue-requests", String.valueOf(couponId),
                    "{\"requestId\":\"" + requestId + "\",\"couponId\":" + couponId + ",\"userId\":" + ghost + "}");

            assertThat(dlq.recordsOf(String.valueOf(couponId), 1)).hasSize(1);
        }
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(fixture.status(requestId))
                .isEqualTo(CouponIssueStatus.FAILED_PREFIX + "SERVER_ERROR"));
        assertThat(stockRepository.getStock(couponId)).isEqualTo(10L);
        assertThat(stockRepository.getIssuedUsers(couponId)).isEmpty();
    }

    @Test
    @DisplayName("한 쿠폰의 요청 레코드는 모두 한 파티션에 실린다")
    void issue_한_쿠폰의_레코드는_한_파티션이다() throws Exception {
        Long couponId = fixture.coupon(40);
        stockRepository.initStock(couponId, 40L);
        try (CouponKafkaTopicTail tail = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-requests")) {
            List<CouponIssueResult> results = issueAtOnce(couponId, fixture.users(40));

            assertThat(results).allMatch(r -> r.status() == CouponIssueResult.Status.SUCCESS);
            List<ConsumerRecord<String, String>> records = tail.recordsOf(String.valueOf(couponId), 40);
            assertThat(records).hasSize(40);
            assertThat(records.stream().map(ConsumerRecord::partition).distinct()).hasSize(1);
        }
    }
}
