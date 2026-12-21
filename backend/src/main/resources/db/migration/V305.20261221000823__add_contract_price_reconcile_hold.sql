-- 既存契約は停止なし。照合できた確定不一致だけを後から記録する。
ALTER TABLE billing_contracts
    ADD COLUMN price_reconcile_reason VARCHAR(64) NULL,
    ADD COLUMN price_reconcile_checked_at DATETIME(6) NULL,
    ADD COLUMN price_reconcile_requested_at DATETIME(6) NULL;
