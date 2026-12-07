package groom.backend.infrastructure.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import groom.backend.application.coupon.CouponIssueBatchWriter;
import groom.backend.application.coupon.CouponIssueSignal;
import groom.backend.application.coupon.CouponIssueStatus;
import groom.backend.application.coupon.CouponKafkaTopicTail;
import groom.backend.application.coupon.CouponStockRedisRepository;
import groom.backend.application.coupon.CouponStreamFixture;
import groom.backend.application.coupon.MyCouponCacheEvictor;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.interfaces.auth.persistence.SpringDataUserRepository;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 쿠폰 요청 토픽의 배치 처리 (실 PostgreSQL + Redis + Kafka 필요). 리스너는 시험 설정이 켜지 않으므로 배치를 직접 넘긴다
 */
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("쿠폰 kafka 컨슈머")
class CouponKafkaConsumerTest {

    private static final String TOPIC = "coupon-issue-requests";

    @Autowired
    private CouponKafkaConsumer consumer;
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
    @MockitoSpyBean
    private CouponIssueBatchWriter batchWriter;
    @MockitoSpyBean
    private CouponIssueSignal signal;
    @MockitoSpyBean
    private MyCouponCacheEvictor evictor;
    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    private CouponStreamFixture fixture;
    private Long couponId;
    private long offset;

    @BeforeEach
    void setUp() {
        fixture = new CouponStreamFixture(couponRepository, couponIssueRepository, userRepository, redis);
        couponId = coupon(10);
    }

    @AfterEach
    void tearDown() {
        reset(batchWriter, signal, evictor);
        fixture.cleanup();
    }

    private Long coupon(long quantity) {
        Long id = fixture.coupon(quantity);
        stockRepository.initStock(id, quantity);
        return id;
    }

    // 접수가 한 일(게이트 예약 · WAITING)을 한 뒤 토픽에 실렸을 레코드를 만든다
    private ConsumerRecord<String, String> accepted(Long coupon, Long user, String requestId) {
        stockRepository.reserve(coupon, user, requestId);
        return record(coupon, "{\"requestId\":\"" + requestId + "\",\"couponId\":" + coupon + ",\"userId\":" + user + "}");
    }

    private ConsumerRecord<String, String> record(Long coupon, String value) {
        return new ConsumerRecord<>(TOPIC, 0, offset++, String.valueOf(coupon), value);
    }

    private long rows(Long coupon) {
        return couponIssueRepository.countByCoupon_Id(coupon);
    }

    @Test
    @DisplayName("두 쿠폰의 레코드가 섞인 한 배치는 쿠폰마다 batch writer 를 한 번 부른다")
    void consume_쿠폰마다_한_번_넣는다() {
        Long other = coupon(10);
        List<Long> users = fixture.users(2);
        String a1 = fixture.requestId();
        String b1 = fixture.requestId();
        String a2 = fixture.requestId();
        String b2 = fixture.requestId();

        consumer.consume(List.of(accepted(couponId, users.get(0), a1), accepted(other, users.get(0), b1),
                accepted(couponId, users.get(1), a2), accepted(other, users.get(1), b2)));

        verify(batchWriter).insertAll(couponId, Map.of(users.get(0), a1, users.get(1), a2));
        verify(batchWriter).insertAll(other, Map.of(users.get(0), b1, users.get(1), b2));
        verify(batchWriter, times(2)).insertAll(any(), anyMap());
        assertThat(rows(couponId)).isEqualTo(2);
        assertThat(rows(other)).isEqualTo(2);
    }

    @Test
    @DisplayName("저장 뒤 요청마다 최종 상태 · 완료 신호 · 내 쿠폰 캐시 비움을 낸다 - 자리가 없으면 품절로 마감하고 예약을 되돌린다")
    void consume_최종상태와_완료신호를_낸다() {
        Long scarce = coupon(1);
        stockRepository.initStock(scarce, 2L);
        List<Long> users = fixture.users(2);
        String first = fixture.requestId();
        String second = fixture.requestId();

        consumer.consume(List.of(accepted(scarce, users.get(0), first), accepted(scarce, users.get(1), second)));

        String soldOut = CouponIssueStatus.FAILED_PREFIX + "COUPON_OUT_OF_STOCK";
        assertThat(fixture.status(first)).isEqualTo(CouponIssueStatus.SUCCESS);
        assertThat(fixture.status(second)).isEqualTo(soldOut);
        verify(signal).publish(Map.of(first, CouponIssueStatus.SUCCESS, second, soldOut));
        verify(evictor).evict(users.get(0));
        verify(evictor, times(0)).evict(users.get(1));
        assertThat(stockRepository.getIssuedUsers(scarce)).containsExactly(String.valueOf(users.get(0)));
        assertThat(stockRepository.getStock(scarce)).isEqualTo(1L);
    }

    @Test
    @DisplayName("같은 배치가 두 번 와도 행이 늘지 않고 최종 상태와 재고가 그대로다")
    void consume_재전달은_멱등이다() {
        Long user = fixture.user();
        String requestId = fixture.requestId();
        List<ConsumerRecord<String, String>> batch = List.of(accepted(couponId, user, requestId));

        consumer.consume(batch);
        consumer.consume(batch);

        assertThat(rows(couponId)).isEqualTo(1);
        assertThat(fixture.status(requestId)).isEqualTo(CouponIssueStatus.SUCCESS);
        assertThat(stockRepository.getStock(couponId)).isEqualTo(9L);
    }

    @Test
    @DisplayName("한 배치에 같은 requestId 가 두 번 실려도(재전송) 중복 처리의 재고 반납은 한 번이다")
    void consume_재전송으로_겹친_레코드는_한_번만_센다() {
        Long user = fixture.user();
        // 다른 요청의 행이 이미 있다 - 이 요청은 진짜 중복으로 마감되고 재고를 한 번 돌려받는다
        batchWriter.insertAll(couponId, Map.of(user, fixture.requestId()));
        String requestId = fixture.requestId();
        ConsumerRecord<String, String> record = accepted(couponId, user, requestId);

        consumer.consume(List.of(record, record));

        assertThat(fixture.status(requestId))
                .isEqualTo(CouponIssueStatus.FAILED_PREFIX + "COUPON_ALREADY_ISSUED");
        assertThat(stockRepository.getStock(couponId)).isEqualTo(10L);
    }

    @Test
    @DisplayName("읽을 수 없는 레코드는 DLQ 토픽으로 가고 그 예약을 되돌리며 나머지는 저장한다")
    void consume_읽을_수_없는_레코드는_DLQ로_가고_예약을_되돌린다() {
        List<Long> users = fixture.users(2);
        String good = fixture.requestId();
        String bad = fixture.requestId();
        stockRepository.reserve(couponId, users.get(1), bad);
        // couponId 가 숫자가 아니라 이벤트로 읽히지 않는다. 키와 userId · requestId 로 어느 예약인지는 안다
        String broken = "{\"requestId\":\"" + bad + "\",\"couponId\":\"x\",\"userId\":" + users.get(1) + "}";

        try (CouponKafkaTopicTail dlq = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-dlq")) {
            consumer.consume(List.of(record(couponId, broken), accepted(couponId, users.get(0), good)));

            assertThat(dlq.recordsOf(String.valueOf(couponId), 1))
                    .extracting(ConsumerRecord::value).containsExactly(broken);
        }
        assertThat(rows(couponId)).isEqualTo(1);
        assertThat(fixture.status(good)).isEqualTo(CouponIssueStatus.SUCCESS);
        assertThat(fixture.status(bad)).isEqualTo(CouponIssueStatus.FAILED_PREFIX + "SERVER_ERROR");
        assertThat(stockRepository.getIssuedUsers(couponId)).containsExactly(String.valueOf(users.get(0)));
        assertThat(stockRepository.getStock(couponId)).isEqualTo(9L);
    }

    @Test
    @DisplayName("누구의 요청인지 알 수 없는 레코드는 DLQ 에만 남기고 아무 예약도 건드리지 않는다")
    void consume_식별할_수_없으면_DLQ에만_남긴다() {
        stockRepository.reserve(couponId, fixture.user(), fixture.requestId());

        try (CouponKafkaTopicTail dlq = new CouponKafkaTopicTail(bootstrapServers, "coupon-issue-dlq")) {
            consumer.consume(List.of(record(couponId, "not json")));

            assertThat(dlq.recordsOf(String.valueOf(couponId), 1)).hasSize(1);
        }
        assertThat(stockRepository.getStock(couponId)).isEqualTo(9L);
        assertThat(rows(couponId)).isZero();
    }

    @Test
    @DisplayName("저장이 던지면 예외가 그대로 나가 오프셋이 커밋되지 않고, 다른 쿠폰은 저장되며, 다시 온 배치가 마저 저장한다")
    void consume_저장_실패는_전파된다() {
        Long other = coupon(10);
        Long user = fixture.user();
        String failing = fixture.requestId();
        String fine = fixture.requestId();
        List<ConsumerRecord<String, String>> batch =
                List.of(accepted(couponId, user, failing), accepted(other, user, fine));
        doThrow(new IllegalStateException("DB 저장 실패")).when(batchWriter).insertAll(eq(couponId), anyMap());

        assertThatThrownBy(() -> consumer.consume(batch)).hasMessageContaining("DB 저장 실패");

        assertThat(rows(couponId)).isZero();
        assertThat(fixture.status(failing)).isEqualTo(CouponIssueStatus.WAITING);
        assertThat(fixture.status(fine)).isEqualTo(CouponIssueStatus.SUCCESS);
        assertThat(stockRepository.getStock(couponId)).isEqualTo(9L);

        reset(batchWriter);
        clearInvocations(signal);
        consumer.consume(batch);

        assertThat(rows(couponId)).isEqualTo(1);
        assertThat(rows(other)).isEqualTo(1);
        assertThat(fixture.status(failing)).isEqualTo(CouponIssueStatus.SUCCESS);
    }

    @Test
    @DisplayName("재시도를 다 쓴 배치에 이미 마감한 요청이 섞여 있으면 그 상태 · 재고 · 명단을 건드리지 않는다")
    void abandon_이미_마감한_요청은_그대로_둔다() {
        Long user = fixture.user();
        batchWriter.insertAll(couponId, Map.of(user, fixture.requestId()));
        String duplicate = fixture.requestId();
        ConsumerRecord<String, String> record = accepted(couponId, user, duplicate);
        consumer.consume(List.of(record));
        String verdict = fixture.status(duplicate);

        consumer.abandon(record, new IllegalStateException("같은 배치의 다른 쿠폰이 실패"));

        assertThat(fixture.status(duplicate)).isEqualTo(verdict);
        assertThat(stockRepository.getStock(couponId)).isEqualTo(10L);
        assertThat(stockRepository.getIssuedUsers(couponId)).containsExactly(String.valueOf(user));
    }

    @Test
    @DisplayName("재시도를 다 쓴 레코드는 DLQ 로 보내고 예약을 되돌려 FAILED 로 남긴다 - 행이 이미 있으면 SUCCESS 다")
    void abandon_예약을_되돌리고_커밋된_요청은_성공이다() {
        List<Long> users = fixture.users(2);
        String lost = fixture.requestId();
        String committed = fixture.requestId();
        ConsumerRecord<String, String> lostRecord = accepted(couponId, users.get(0), lost);
        ConsumerRecord<String, String> committedRecord = accepted(couponId, users.get(1), committed);
        batchWriter.insertAll(couponId, Map.of(users.get(1), committed));

        consumer.abandon(lostRecord, new IllegalStateException("poison"));
        consumer.abandon(committedRecord, new IllegalStateException("poison"));

        assertThat(fixture.status(lost)).isEqualTo(CouponIssueStatus.FAILED_PREFIX + "SERVER_ERROR");
        assertThat(fixture.status(committed)).isEqualTo(CouponIssueStatus.SUCCESS);
        assertThat(stockRepository.getIssuedUsers(couponId)).containsExactly(String.valueOf(users.get(1)));
        assertThat(stockRepository.getStock(couponId)).isEqualTo(9L);
    }
}
