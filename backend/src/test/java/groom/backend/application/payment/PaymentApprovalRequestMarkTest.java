package groom.backend.application.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import groom.backend.application.product.ProductStockRedisRepository;
import groom.backend.common.exception.BusinessException;
import groom.backend.common.exception.ErrorCode;
import groom.backend.domain.order.repository.OrderRepository;
import groom.backend.domain.payment.model.Payment;
import groom.backend.infrastructure.payment.TossPaymentClient;
import groom.backend.infrastructure.product.StockWarmUpRunner;
import groom.backend.interfaces.payment.persistence.SpringDataPaymentRepository;
import groom.backend.interfaces.product.persistence.SpringDataProductRepository;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

// Toss 를 부르기 전에 승인 요청 표시(payment_key · requested_at)가 결제 행에 커밋돼 있는지 본다 - 호출 시점의 행은 다른 연결(JdbcTemplate)이 읽으므로 커밋된 값만 보인다
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.kafka.streams.auto-startup=false",
        "payment.consumer.auto-startup=false",
        "payment.confirm.wait-timeout-ms=1000",
        "payment.confirm.poll-interval-ms=50",
        "payment.compensation.retry-delay-ms=600000",
        "payment.reconcile.delay-ms=3600000",
        "payment.pending-reconcile.delay-ms=3600000"
})
@DisplayName("승인 요청 표시 - Toss 호출 전에 결제 행에 남긴다")
class PaymentApprovalRequestMarkTest {

    @MockBean
    private StockWarmUpRunner stockWarmUpRunner; // 1M 시드 워밍업 무력화
    @MockBean
    private PaymentNotificationService paymentNotificationService; // 비동기 부수효과 차단
    @MockBean
    private TossPaymentClient tossPaymentClient; // 호출 시점의 결제 행을 읽는 지점

    @Autowired
    private PaymentApplicationService paymentApplicationService;
    @Autowired
    private RedisTemplate<String, String> redisTemplate;
    @Autowired
    private SpringDataProductRepository productRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private SpringDataPaymentRepository paymentRepository;
    @Autowired
    private JdbcTemplate jdbc;

    private PaymentFixture fixture;
    private UUID productId;
    private Payment payment;
    private String paymentKey;

    @BeforeEach
    void setUp() {
        fixture = new PaymentFixture(productRepository, orderRepository, paymentRepository, jdbc);
        productId = fixture.product(10);
        payment = fixture.payment(productId, 1);
        paymentKey = "pk-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        redisTemplate.delete(ProductStockRedisRepository.STOCK_KEY_PREFIX + productId);
        fixture.cleanup(payment, productId);
    }

    private Map<String, Object> row() {
        return jdbc.queryForMap("SELECT status, payment_key, requested_at FROM payment WHERE id = ?", payment.getId());
    }

    @Test
    @DisplayName("승인요청기록 - Toss 를 부르는 순간 결제 행에는 payment_key 와 requested_at 이 커밋돼 있고 상태는 아직 PENDING 이다")
    void 승인요청기록_Toss호출_시점에_키와_요청시각이_커밋돼_있고_PENDING이다() {
        AtomicReference<Map<String, Object>> atCall = new AtomicReference<>();
        given(tossPaymentClient.confirmPayment(any(), anyString())).willAnswer(invocation -> {
            atCall.set(row());
            return PaymentFixture.tossResponse(paymentKey, PaymentFixture.PRICE);
        });

        ConfirmAsOwner.confirm(paymentApplicationService, payment, paymentKey, PaymentFixture.PRICE);

        assertThat(atCall.get()).as("Toss 호출이 있었다").isNotNull();
        assertThat(atCall.get()).containsEntry("status", "PENDING").containsEntry("payment_key", paymentKey);
        assertThat(atCall.get().get("requested_at")).as("호출 시점의 requested_at").isNotNull();
        assertThat(fixture.statusOf(payment.getId())).as("호출 뒤에는 기존대로 READY").isEqualTo("READY");
    }

    @Test
    @DisplayName("승인요청기록 - Toss 호출이 예외로 끝나도 승인 요청 표시(payment_key · requested_at)는 남는다")
    void 승인요청기록_Toss호출이_예외로_끝나도_표시는_남는다() {
        given(tossPaymentClient.confirmPayment(any(), anyString()))
                .willThrow(new BusinessException(ErrorCode.PAYMENT_PG_REJECTED));

        assertThatThrownBy(() -> ConfirmAsOwner.confirm(paymentApplicationService, payment, paymentKey, PaymentFixture.PRICE))
                .isInstanceOf(BusinessException.class);

        Map<String, Object> after = row();
        assertThat(after).containsEntry("payment_key", paymentKey).containsEntry("status", "FAILED");
        assertThat(after.get("requested_at")).isNotNull();
    }

    @Test
    @DisplayName("승인요청기록 - 같은 키로 다시 확정하면 표시를 새로 남기고 기존처럼 Toss 를 부른다")
    void 승인요청기록_같은_키로_다시_확정하면_기존처럼_Toss를_부른다() {
        given(tossPaymentClient.confirmPayment(any(), anyString()))
                .willReturn(PaymentFixture.tossResponse(paymentKey, PaymentFixture.PRICE));
        // 첫 요청이 표시만 남기고 프로세스가 죽은 모양(PENDING + payment_key + requested_at)을 직접 만든다
        jdbc.update("UPDATE payment SET payment_key = ?, requested_at = now() - interval '1 minute' WHERE id = ?", paymentKey, payment.getId());
        Object firstMark = row().get("requested_at");

        ConfirmAsOwner.confirm(paymentApplicationService, payment, paymentKey, 1000);

        assertThat(fixture.statusOf(payment.getId())).isEqualTo("READY");
        assertThat(row().get("payment_key")).isEqualTo(paymentKey);
        assertThat(row().get("requested_at")).as("확정이 표시 시각을 새로 남긴다(READY 로 가며 갱신)").isNotEqualTo(firstMark);
    }

    @Test
    @DisplayName("승인요청기록 - 승인 요청 표시가 다른 키로 남아 있는 PENDING 결제를 새 키로 확정하면 Toss 를 부르지 않고 이전 시도를 확인 중이라고 거절한다")
    void 승인요청기록_다른_키의_표시가_남은_PENDING_결제는_Toss를_부르지_않고_거절한다() {
        String oldKey = "old-" + UUID.randomUUID();
        jdbc.update("UPDATE payment SET payment_key = ?, requested_at = now() - interval '1 minute' WHERE id = ?", oldKey, payment.getId());

        assertThatThrownBy(() -> ConfirmAsOwner.confirm(paymentApplicationService, payment, paymentKey, PaymentFixture.PRICE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("이전 결제 시도");

        verify(tossPaymentClient, never()).confirmPayment(any(), anyString());
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("payment_key", oldKey);
    }
}
