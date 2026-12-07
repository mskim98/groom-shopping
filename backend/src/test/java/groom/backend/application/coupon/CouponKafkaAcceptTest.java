package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.ClusterAuthorizationException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.OutOfOrderSequenceException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaProducerException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * kafka 접수 - 게이트를 통과한 요청이 couponId 키로 토픽에 실리고, 발행 실패의 종류에 따라 예약을 되돌리거나 남기는지 본다
 * (실 PostgreSQL + Redis + Kafka 필요). 발행 실패는 템플릿을 대역으로 바꾼 서비스를 따로 만들어 낸다
 */
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("쿠폰 kafka 접수")
class CouponKafkaAcceptTest {

    private static final long STOCK = 10L;

    @Autowired
    private CouponKafkaAcceptService acceptService;
    @Autowired
    private CouponAsyncIssueService asyncIssueService;
    @Autowired
    private CouponStockRedisRepository stockRepository;
    @Autowired
    private CouponIssueSignal signal;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private CouponRepository couponRepository;
    @Autowired
    private CouponIssueRepository couponIssueRepository;
    @Autowired
    private SpringDataUserRepository userRepository;
    @Autowired
    private StringRedisTemplate redis;
    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    private CouponStreamFixture fixture;
    private Long couponId;
    private Long userId;

    @BeforeEach
    void setUp() {
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
        couponId = fixture.coupon(STOCK);
        stockRepository.initStock(couponId, STOCK);
        userId = fixture.user();
    }

    @AfterEach
    void tearDown() {
        fixture.cleanup();
    }

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> broken = mock(KafkaTemplate.class);

    private CouponKafkaAcceptService serviceWithBrokenTemplate() {
        return new CouponKafkaAcceptService(asyncIssueService, broken, objectMapper, stockRepository, signal);
    }

    // 비동기 실패는 spring-kafka 가 KafkaProducerException 으로 감싸 future 에 담는다
    private static CompletableFuture<SendResult<String, String>> failed(Throwable cause) {
        return CompletableFuture.failedFuture(new KafkaProducerException(
                new ProducerRecord<>("coupon-issue-requests", "key", "value"), "Failed to send", cause));
    }

    static Stream<Throwable> neverWritten() {
        return Stream.of(new RecordTooLargeException("too large"), new InvalidTopicException("bad topic"),
                new TopicAuthorizationException("topic"), new ClusterAuthorizationException("cluster"),
                new SerializationException("serialize"), new ExecutionException(new RecordTooLargeException("wrapped")));
    }

    static Stream<Throwable> mayHaveBeenWritten() {
        return Stream.of(new OutOfOrderSequenceException("sequence"), new ProducerFencedException("fenced"),
                new IllegalStateException("unexpected"));
    }

    private void assertReservationKept() {
        assertThat(stockRepository.getStock(couponId)).isEqualTo(STOCK - 1);
        assertThat(stockRepository.getIssuedUsers(couponId)).containsExactly(String.valueOf(userId));
    }

    private void assertReservationReleased() {
        assertThat(stockRepository.getStock(couponId)).isEqualTo(STOCK);
        assertThat(stockRepository.getIssuedUsers(couponId)).isEmpty();
    }

    @Test
    @DisplayName("게이트를 통과하면 couponId 를 키로 요청 한 건을 coupon-issue-requests 에 싣는다")
    void enqueue_couponId_키로_한_건을_싣는다() throws Exception {
        try (CouponKafkaTopicTail tail = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-requests")) {
            CouponIssueResult result = acceptService.enqueue(couponId, userId);

            assertThat(result.status()).isEqualTo(CouponIssueResult.Status.ACCEPTED);
            List<ConsumerRecord<String, String>> records = tail.recordsOf(String.valueOf(couponId), 1);
            assertThat(records).hasSize(1);
            JsonNode value = objectMapper.readTree(records.get(0).value());
            assertThat(value.path("couponId").asLong()).isEqualTo(couponId);
            assertThat(value.path("userId").asLong()).isEqualTo(userId);
            assertThat(value.path("requestId").asText()).isEqualTo(result.requestId());
            assertThat(fixture.status(result.requestId())).isEqualTo(CouponIssueStatus.WAITING);
            assertReservationKept();
        }
    }

    @Test
    @DisplayName("같은 쿠폰의 요청은 사용자가 달라도 같은 파티션에 실린다")
    void enqueue_같은_쿠폰은_같은_파티션이다() {
        List<Long> users = fixture.users(8);
        try (CouponKafkaTopicTail tail = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-requests")) {
            users.forEach(user -> acceptService.enqueue(couponId, user));

            List<ConsumerRecord<String, String>> records = tail.recordsOf(String.valueOf(couponId), users.size());
            assertThat(records).hasSize(users.size());
            assertThat(records).extracting(ConsumerRecord::partition).containsOnly(records.get(0).partition());
        }
    }

    @Test
    @DisplayName("kafka 접수는 쿠폰의 Redis Stream 에 싣지 않는다")
    void enqueue_스트림에_싣지_않는다() {
        assertThat(acceptService.enqueue(couponId, userId).status()).isEqualTo(CouponIssueResult.Status.ACCEPTED);

        assertThat(stockRepository.streamLength(couponId)).isZero();
        assertThat(redis.hasKey(CouponStockRedisRepository.streamKey(couponId))).isFalse();
    }

    @Test
    @DisplayName("게이트가 거절한 요청(품절)은 발행하지 않는다")
    void enqueue_품절은_발행하지_않는다() {
        stockRepository.initStock(couponId, 0L);

        assertThat(serviceWithBrokenTemplate().enqueue(couponId, userId).status())
                .isEqualTo(CouponIssueResult.Status.SOLD_OUT);

        verify(broken, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("send 가 동기로 던지면 예약을 되돌리고 WAITING 상태를 남기지 않는다")
    void enqueue_동기_실패는_예약을_되돌린다() {
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        when(broken.send(anyString(), anyString(), payload.capture()))
                .thenThrow(new KafkaException("Send failed", new TimeoutException("metadata")));

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        assertThat(result.status()).isEqualTo(CouponIssueResult.Status.UNAVAILABLE);
        assertReservationReleased();
        assertThat(fixture.status(requestIdOf(payload.getValue()))).isNull();
        verify(broken, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("전송이 시간 초과면 예약을 남긴 채 같은 requestId 로 한 번 다시 보낸다")
    void enqueue_시간초과는_같은_requestId로_다시_보낸다() {
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        when(broken.send(anyString(), anyString(), payload.capture()))
                .thenReturn(failed(new TimeoutException("delivery")))
                .thenReturn(new CompletableFuture<>());

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        assertThat(result.status()).isEqualTo(CouponIssueResult.Status.ACCEPTED);
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> verify(broken, times(2)).send(anyString(), anyString(), anyString()));
        assertThat(payload.getAllValues()).hasSize(2).containsOnly(payload.getAllValues().get(0));
        assertThat(requestIdOf(payload.getValue())).isEqualTo(result.requestId());
        assertThat(fixture.status(result.requestId())).isEqualTo(CouponIssueStatus.WAITING);
        assertReservationKept();
        redis.delete(CouponStockRedisRepository.statusKey(result.requestId()));
    }

    @Test
    @DisplayName("다시 보낸 것까지 실패해도 되돌리지 않고 더 보내지 않으며 대조 대상으로 표시한다 - 앞 전송이 브로커에 있을 수 있다")
    void enqueue_재전송_실패도_되돌리지_않는다() {
        when(broken.send(anyString(), anyString(), anyString()))
                .thenReturn(failed(new TimeoutException("delivery")))
                .thenReturn(failed(new RecordTooLargeException("resend rejected")));

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> verify(broken, times(2)).send(anyString(), anyString(), anyString()));
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            verify(broken, times(2)).send(anyString(), anyString(), anyString());
            assertReservationKept();
        });
        assertThat(fixture.status(result.requestId())).isEqualTo(CouponIssueStatus.WAITING);
        String mark = result.requestId() + ":" + couponId + ":" + userId;
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                redis.opsForSet().isMember("coupon:issue:publish-uncertain", mark)).isTrue());
        redis.opsForSet().remove("coupon:issue:publish-uncertain", mark);
        redis.delete(CouponStockRedisRepository.statusKey(result.requestId()));
    }

    @Test
    @DisplayName("첫 전송을 브로커가 거절했으면 예약을 되돌리고 FAILED 를 남긴다")
    void enqueue_비동기_확정_실패는_되돌리고_FAILED다() {
        when(broken.send(anyString(), anyString(), anyString()))
                .thenReturn(failed(new RecordTooLargeException("rejected")));

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(fixture.status(result.requestId()))
                .isEqualTo(CouponIssueStatus.FAILED_PREFIX + "SERVER_ERROR"));
        assertReservationReleased();
        verify(broken, times(1)).send(anyString(), anyString(), anyString());
        redis.delete(CouponStockRedisRepository.statusKey(result.requestId()));
    }

    @ParameterizedTest(name = "로그에 없음이 확실한 원인은 되돌리고 FAILED 로 남긴다: {0}")
    @MethodSource("neverWritten")
    void enqueue_로그에_없는_원인은_되돌린다(Throwable cause) {
        when(broken.send(anyString(), anyString(), anyString())).thenReturn(failed(cause));

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(fixture.status(result.requestId()))
                .isEqualTo(CouponIssueStatus.FAILED_PREFIX + "SERVER_ERROR"));
        assertReservationReleased();
        verify(broken, times(1)).send(anyString(), anyString(), anyString());
        redis.delete(CouponStockRedisRepository.statusKey(result.requestId()));
    }

    @ParameterizedTest(name = "기록 여부를 증명하지 못하는 원인은 되돌리지 않고 같은 requestId 로 한 번 다시 보낸다: {0}")
    @MethodSource("mayHaveBeenWritten")
    void enqueue_기록_여부를_모르면_다시_보낸다(Throwable cause) {
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        when(broken.send(anyString(), anyString(), payload.capture()))
                .thenReturn(failed(cause))
                .thenReturn(new CompletableFuture<>());

        CouponIssueResult result = serviceWithBrokenTemplate().enqueue(couponId, userId);

        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> verify(broken, times(2)).send(anyString(), anyString(), anyString()));
        assertThat(payload.getAllValues()).hasSize(2).containsOnly(payload.getAllValues().get(0));
        assertThat(requestIdOf(payload.getValue())).isEqualTo(result.requestId());
        assertThat(fixture.status(result.requestId())).isEqualTo(CouponIssueStatus.WAITING);
        assertReservationKept();
        redis.delete(CouponStockRedisRepository.statusKey(result.requestId()));
    }

    private String requestIdOf(String payload) {
        try {
            return objectMapper.readTree(payload).path("requestId").asText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
