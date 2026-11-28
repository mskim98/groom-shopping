package groom.backend.application.payment;

import groom.backend.common.exception.BusinessException;
import groom.backend.common.exception.ErrorCode;
import groom.backend.domain.payment.model.Payment;
import groom.backend.domain.payment.repository.PaymentRepository;
import groom.backend.infrastructure.payment.TossBulkheadFullException;
import groom.backend.infrastructure.payment.TossCircuitOpenException;
import groom.backend.infrastructure.payment.TossPaymentClient;
import groom.backend.infrastructure.payment.dto.TossPaymentConfirmRequest;
import groom.backend.infrastructure.payment.dto.TossPaymentResponse;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 승인 요청 표시(payment_key + requested_at)를 단 채 PENDING 에 멈춘 결제의 안전망. confirm 이 Toss 를 부르기 전에 표시를 커밋하므로,
// Toss 승인 답과 READY 커밋 사이에서 프로세스가 죽으면 Toss 는 승인했는데 결제는 표시만 단 PENDING 으로 남는다(주문 · 환불 · 이벤트 모두 없음). 이를 되찾는다
// 방법: 같은 Idempotency-Key 로 승인을 다시 요청한다 - 코드의 재시도(@Retry)와 클라이언트 재확정이 이미 하는 일이라 새 PG API 가 필요 없다. 기존 클라이언트를 거치므로 서킷 · 격벽이 그대로 적용된다
//   승인됨 → recordApprovedInTx(READY + outbox 한 커밋, 나머지는 컨슈머) · 확정 거절(4xx) → 확정 경로와 같은 FAILED 처리 · 시간 초과 · 서킷 열림 · 격벽 가득 · 그 밖의 PG 오류 → 그대로 두고 다음 회차
// 인스턴스가 여럿이어도 같은 결제를 동시에 집지 않는다 - findStalePending 이 FOR UPDATE SKIP LOCKED 로 집는 즉시 updated_at 을 갱신한다(임대). READY 대사와 같은 모양이다
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentPendingReconciler {

    private static final int BATCH_SIZE = 100;
    private static final String FAILURE_CODE = "TOSS_CONFIRM_FAILED";

    private final PaymentRepository paymentRepository;
    private final PaymentApplicationService paymentApplicationService;
    private final TossPaymentClient tossPaymentClient;

    // 표시가 이만큼 오래된 결제만 본다. 확정 요청 한 건이 PG 를 부르는 가장 긴 시간보다 길어야 아직 응답을 기다리는 요청의 결제를 건드리지 않는다
    // 그 시간 = 격벽 자리 대기 10초 + 시도 2번 x (풀 대기 2초 + 연결 3초 + 응답 60초) + 재시도 간격 0.2초 + 승인 뒤 READY 커밋의 DB 연결 대기 10초 = 150.2초 → 기본 180초(여유 30초)
    @Value("${payment.pending-reconcile.age-ms:180000}")
    private long ageMs = 180000;
    // 한 번 집은 결제를 다시 집기까지의 임대. 주기와 같게 둔다(다음 회차에 다시 본다)
    @Value("${payment.pending-reconcile.lease-ms:30000}")
    private long leaseMs = 30000;

    // initialDelay 도 주기와 같게 둔다 - 기동 직후 첫 회차가 다른 곳이 남긴 오래된 행을 바로 처리하지 않게 한다
    @Scheduled(fixedDelayString = "${payment.pending-reconcile.delay-ms:30000}", initialDelayString = "${payment.pending-reconcile.delay-ms:30000}")
    public void reconcilePendingApprovals() {
        LocalDateTime now = LocalDateTime.now();
        List<Payment> stale = paymentRepository.findStalePending(now.minusNanos(ageMs * 1_000_000), now.minusNanos(leaseMs * 1_000_000), BATCH_SIZE);
        for (Payment payment : stale) {
            try {
                reconcile(payment);
            } catch (Exception e) {
                // 한 건의 실패가 나머지 대사를 막지 않는다. 다음 회차에 다시 본다
                log.error("[PAYMENT_PENDING_RECONCILE] 대사 실패(다음 회차에 재시도) - PaymentId: {}, Error: {}", payment.getId(), e.getMessage(), e);
            }
        }
    }

    private void reconcile(Payment payment) {
        String paymentKey = payment.getPaymentKeyValue();
        TossPaymentResponse response;
        try {
            response = tossPaymentClient.confirmPayment(
                    new TossPaymentConfirmRequest(paymentKey, payment.getOrderId().toString(), payment.getAmountValue()), paymentKey);
        } catch (BusinessException e) {
            if (e.getErrorCode() == ErrorCode.PAYMENT_PG_REJECTED) {
                // 확정 거절 - 승인된 적이 없다. 확정 경로가 4xx 거절에 하는 일과 같다(보상 의도는 남기지 않고 FAILED)
                log.warn("[PAYMENT_PENDING_RECONCILE] branch=REJECTED, FAILED 로 닫음 - PaymentId: {}", payment.getId());
                paymentApplicationService.markPaymentFailed(payment.getId(), FAILURE_CODE, e.getMessage(), paymentKey);
                return;
            }
            // 시간 초과 · 서킷 열림 · 격벽 가득 · 그 밖의 PG 오류 - 승인 여부를 알 수 없거나 지금은 부를 수 없다. 표시를 그대로 두고 다음 회차에 다시 본다
            boolean retryable = e instanceof TossCircuitOpenException || e instanceof TossBulkheadFullException
                    || e.getErrorCode() == ErrorCode.PAYMENT_PG_TIMEOUT || e.getErrorCode() == ErrorCode.PAYMENT_PG_FAILURE;
            log.info("[PAYMENT_PENDING_RECONCILE] branch=LEFT, 다음 회차에 재시도 - PaymentId: {}, Error: {}, Retryable: {}", payment.getId(), e.getErrorCode(), retryable);
            return;
        }
        // 승인됨 - READY + outbox 를 한 커밋으로 남긴다. 그사이 클라이언트 재확정이 먼저 READY 로 만들었으면 false 이고 outbox 는 한 행 그대로다
        boolean recorded = paymentApplicationService.recordApprovedInTx(payment.getId(), response, List.of());
        if (recorded) {
            log.info("[PAYMENT_PENDING_RECORDED] PaymentId: {}, OrderId: {}", payment.getId(), payment.getOrderId());
        } else {
            log.info("[PAYMENT_PENDING_RECONCILE] branch=ALREADY_READY, 다른 확정이 먼저 기록함 - PaymentId: {}", payment.getId());
        }
    }
}
