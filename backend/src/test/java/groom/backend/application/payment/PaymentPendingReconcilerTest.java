package groom.backend.application.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import groom.backend.application.product.ProductStockRedisRepository;
import groom.backend.common.exception.BusinessException;
import groom.backend.common.exception.ErrorCode;
import groom.backend.domain.order.repository.OrderRepository;
import groom.backend.domain.payment.model.Payment;
import groom.backend.infrastructure.payment.TossBulkheadFullException;
import groom.backend.infrastructure.payment.TossCircuitOpenException;
import groom.backend.infrastructure.payment.TossPaymentClient;
import groom.backend.infrastructure.payment.dto.TossPaymentConfirmRequest;
import groom.backend.infrastructure.payment.dto.TossPaymentResponse;
import groom.backend.infrastructure.product.StockWarmUpRunner;
import groom.backend.interfaces.payment.persistence.SpringDataPaymentRepository;
import groom.backend.interfaces.product.persistence.SpringDataProductRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

// 스케줄 주기는 늘려 두고 시험이 대사 메서드를 직접 부른다. 나이(age-ms)는 3분 · 임대(lease-ms)는 1분, 시험은 표시 시각을 10분 전 · 10초 전으로 직접 둔다
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.kafka.streams.auto-startup=false",
        "payment.consumer.auto-startup=false",
        "payment.compensation.retry-delay-ms=600000",
        "payment.reconcile.delay-ms=3600000",
        "payment.pending-reconcile.delay-ms=3600000",
        "payment.pending-reconcile.age-ms=180000",
        "payment.pending-reconcile.lease-ms=60000"
})
@DisplayName("승인 요청 표시를 달고 PENDING 에 멈춘 결제 대사")
class PaymentPendingReconcilerTest {

    @MockBean
    private StockWarmUpRunner stockWarmUpRunner; // 1M 시드 워밍업 무력화
    @MockBean
    private PaymentNotificationService paymentNotificationService; // 비동기 부수효과 차단
    @MockBean
    private TossPaymentClient tossPaymentClient; // 같은 멱등키로 다시 부르는지 확인하는 지점

    @Autowired
    private PaymentPendingReconciler reconciler;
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

    // 승인 요청 표시를 달고 프로세스가 죽은 결제 - PENDING, payment_key, requested_at(= 표시 시각), updated_at 도 같은 시각이다
    // 시각은 앱(JVM)의 지역 시간 기준 LocalDateTime 이라 SQL 이 아니라 파라미터로 넣는다
    private void markRequested(long secondsAgo) {
        java.time.LocalDateTime at = java.time.LocalDateTime.now().minusSeconds(secondsAgo);
        jdbc.update("UPDATE payment SET payment_key = ?, requested_at = ?, updated_at = ? WHERE id = ?", paymentKey, at, at, payment.getId());
    }

    private int outboxRows() {
        return jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE aggregate_id = ?", Integer.class, payment.getId());
    }

    private TossPaymentResponse approved() {
        return PaymentFixture.tossResponse(paymentKey, PaymentFixture.PRICE);
    }

    @Test
    @DisplayName("미확정승인 - 표시가 나이보다 오래됐고 PG 가 같은 멱등키 재요청에 승인하면 READY 와 outbox 한 행이 된다")
    void 미확정승인_나이보다_오래된_표시는_같은_키로_다시_승인받아_READY와_outbox_한_행이_된다() {
        markRequested(600);
        given(tossPaymentClient.confirmPayment(any(), anyString())).willReturn(approved());

        reconciler.reconcilePendingApprovals();

        ArgumentCaptor<TossPaymentConfirmRequest> body = ArgumentCaptor.forClass(TossPaymentConfirmRequest.class);
        verify(tossPaymentClient).confirmPayment(body.capture(), eq(paymentKey));
        assertThat(body.getValue().getOrderId()).isEqualTo(payment.getOrderId().toString());
        assertThat(body.getValue().getAmount()).isEqualTo(PaymentFixture.PRICE);
        assertThat(fixture.statusOf(payment.getId())).isEqualTo("READY");
        assertThat(outboxRows()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT event_type FROM payment_outbox WHERE aggregate_id = ?", String.class, payment.getId()))
                .isEqualTo("PaymentApproved");
    }

    @Test
    @DisplayName("미확정승인 - 표시가 나이보다 젊으면 건드리지 않고 PG 도 부르지 않는다")
    void 미확정승인_나이보다_젊은_표시는_건드리지_않고_PG를_부르지_않는다() {
        markRequested(10);
        // 임대(updated_at)는 이미 풀린 상태로 둔다 - 표시 나이만으로 걸러지는지 보려는 것이다(임대가 막아 주면 나이 조건이 빠져도 통과한다)
        jdbc.update("UPDATE payment SET updated_at = ? WHERE id = ?", java.time.LocalDateTime.now().minusMinutes(10), payment.getId());

        reconciler.reconcilePendingApprovals();

        verify(tossPaymentClient, never()).confirmPayment(any(), anyString());
        assertThat(fixture.statusOf(payment.getId())).isEqualTo("PENDING");
        assertThat(outboxRows()).isZero();
    }

    @Test
    @DisplayName("미확정승인 - 승인 요청 표시가 없는 PENDING 결제는 건드리지 않는다")
    void 미확정승인_표시가_없는_PENDING_결제는_건드리지_않는다() {
        jdbc.update("UPDATE payment SET updated_at = now() - interval '1 hour' WHERE id = ?", payment.getId());

        reconciler.reconcilePendingApprovals();

        verify(tossPaymentClient, never()).confirmPayment(any(), anyString());
        assertThat(fixture.statusOf(payment.getId())).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("미확정승인 - PG 가 확정 거절하면 확정 경로의 실패 처리(FAILED)로 끝나고 outbox 행은 없다")
    void 미확정승인_PG가_확정_거절하면_FAILED이고_outbox_행이_없다() {
        markRequested(600);
        given(tossPaymentClient.confirmPayment(any(), anyString())).willThrow(new BusinessException(ErrorCode.PAYMENT_PG_REJECTED));

        reconciler.reconcilePendingApprovals();

        assertThat(fixture.statusOf(payment.getId())).isEqualTo("FAILED");
        assertThat(fixture.failureCodeOf(payment.getId())).isEqualTo("TOSS_CONFIRM_FAILED");
        assertThat(outboxRows()).isZero();
        assertThat(fixture.compensationCountOf(payment.getId())).as("승인된 적이 없는 거절은 보상을 남기지 않는다").isZero();
    }

    @Test
    @DisplayName("미확정승인 - PG 시간 초과 · 서킷 열림 · 격벽 가득이면 PENDING 과 표시를 그대로 두고 다음 회차로 넘긴다")
    void 미확정승인_시간초과_서킷열림_격벽가득이면_PENDING과_표시를_그대로_둔다() {
        for (RuntimeException failure : List.<RuntimeException>of(
                new BusinessException(ErrorCode.PAYMENT_PG_TIMEOUT), new TossCircuitOpenException(), new TossBulkheadFullException())) {
            markRequested(600);
            // 앞 반복이 이미 던지게 해 둔 모의에 given(...) 으로 다시 거는 호출이 던지므로 doThrow 로 건다
            doThrow(failure).when(tossPaymentClient).confirmPayment(any(), anyString());

            reconciler.reconcilePendingApprovals();

            assertThat(fixture.statusOf(payment.getId())).as(failure.getClass().getSimpleName()).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT payment_key FROM payment WHERE id = ?", String.class, payment.getId())).isEqualTo(paymentKey);
            assertThat(jdbc.queryForObject("SELECT requested_at IS NOT NULL FROM payment WHERE id = ?", Boolean.class, payment.getId())).isTrue();
            assertThat(outboxRows()).isZero();
            assertThat(fixture.compensationCountOf(payment.getId())).isZero();
        }
    }

    @Test
    @DisplayName("미확정승인 - PG 호출 중에 클라이언트 재확정이 먼저 READY 로 만들었어도 outbox 는 한 행이다")
    void 미확정승인_그사이_재확정이_READY로_만들었어도_outbox는_한_행이다() {
        markRequested(600);
        given(tossPaymentClient.confirmPayment(any(), anyString())).willAnswer(invocation -> {
            // 대사기가 PG 응답을 기다리는 사이 클라이언트 재확정이 같은 승인을 READY + outbox 로 기록한다
            paymentApplicationService.recordApprovedInTx(payment.getId(), approved(), List.of());
            return approved();
        });

        reconciler.reconcilePendingApprovals();

        assertThat(fixture.statusOf(payment.getId())).isEqualTo("READY");
        assertThat(outboxRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("미확정승인 - 한 번 집은 결제는 주기 안에 다시 집지 않는다")
    void 미확정승인_한번_집은_결제는_다음_주기_전에는_다시_집지_않는다() {
        markRequested(600);
        given(tossPaymentClient.confirmPayment(any(), anyString())).willThrow(new BusinessException(ErrorCode.PAYMENT_PG_TIMEOUT));

        reconciler.reconcilePendingApprovals();
        reconciler.reconcilePendingApprovals();

        verify(tossPaymentClient, org.mockito.Mockito.times(1)).confirmPayment(any(), anyString());
    }
}
