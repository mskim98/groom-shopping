-- 원장 쪽(한정 판매 경로) - StockLedgerRepository.insertLedger 의 INSERT 에 값을 채운 것이다(REDIS 모드의 SALE 은 applied = false)
-- 결제마다 payment_id 가 다르므로 gen_random_uuid() 로 채운다. 한 문장 = 한 트랜잭션
INSERT INTO stock_ledger (payment_id, product_id, qty, kind, applied, applied_at) VALUES (gen_random_uuid(), 'f1a50000-0000-4000-8000-000000000001', 1, 'SALE', false, CASE WHEN false THEN now() END) ON CONFLICT (payment_id, product_id, kind) DO NOTHING;
