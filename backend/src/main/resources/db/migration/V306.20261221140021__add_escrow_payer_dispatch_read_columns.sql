-- 支払者負担返金の工程を読むために、旧行と既存の処理を維持する nullable 列を先行追加する。
ALTER TABLE escrow_refund_attempts
    ADD COLUMN payer_dispatch_stage VARCHAR(24) NULL,
    ADD COLUMN stripe_transfer_reversal_id VARCHAR(100) NULL;
