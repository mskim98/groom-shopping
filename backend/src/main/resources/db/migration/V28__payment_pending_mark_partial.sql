-- 승인 요청 표시를 단 PENDING 결제 대사(PaymentPendingReconciler): status = 'PENDING' AND requested_at IS NOT NULL AND requested_at < ? ORDER BY requested_at (30초 주기)
-- 주문만 만들고 결제하지 않은 PENDING 행은 requested_at 이 비어 인덱스에 들지 않는다 - 표시가 있는 PENDING 행만 담는 부분 인덱스라 READY 대사의 V23 인덱스처럼 작다
CREATE INDEX IF NOT EXISTS idx_payment_pending_requested ON payment (requested_at) WHERE status = 'PENDING' AND requested_at IS NOT NULL;
