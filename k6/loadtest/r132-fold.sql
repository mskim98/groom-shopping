-- 원장 쪽에서 초당 한 번 도는 접어 넣기 - StockLedgerApplyJob 이 StockLedgerService.applyProduct 로 하는 일: lockProductSkipLocked · claimUnapplied · lowerStock · markApplied 를 한 트랜잭션에
-- shortcut: 앱은 id 목록을 IN (?, ?, …) 로 넘기고 여기는 \gset 으로 받은 목록을 문장에 풀어 쓴다, 목록이 길어지는 만큼 문장 해석 비용이 앱과 다를 수 있다 - 접어 넣을 행이 없을 때 UPDATE 를 건너뛰는 앱의 조기 반환은 ":s <> 0" 조건으로 맞춘다
BEGIN;
SELECT 1 FROM product WHERE id = 'f1a50000-0000-4000-8000-000000000001' FOR NO KEY UPDATE SKIP LOCKED;
SELECT coalesce(sum(qty), 0) AS s, coalesce(string_agg(id::text, ','), '-1') AS ids FROM (SELECT id, qty FROM stock_ledger WHERE product_id = 'f1a50000-0000-4000-8000-000000000001' AND applied = false ORDER BY id FOR UPDATE SKIP LOCKED) c \gset
UPDATE product SET stock = stock - :s, version = COALESCE(version, 0) + 1 WHERE id = 'f1a50000-0000-4000-8000-000000000001' AND :s <> 0;
UPDATE stock_ledger SET applied = true, applied_at = now() WHERE id IN (:ids);
END;
\sleep 1s
