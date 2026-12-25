-- 応答不明時に元の試行だけを照合する。既存行は情報不足として NULL のまま保留する。
ALTER TABLE escrow_refund_attempts
    ADD COLUMN stripe_payment_intent_id VARCHAR(100) NULL,
    ADD COLUMN stripe_charge_id VARCHAR(100) NULL,
    ADD COLUMN stripe_transfer_id VARCHAR(100) NULL,
    ADD COLUMN refund_sequence INT NULL,
    ADD COLUMN settlement_amount BIGINT NULL,
    ADD COLUMN residual_before BIGINT NULL,
    ADD COLUMN dispatch_started_at DATETIME(6) NULL;
