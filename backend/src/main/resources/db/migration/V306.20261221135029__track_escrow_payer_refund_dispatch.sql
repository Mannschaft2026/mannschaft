-- 新規の支払者負担返金だけに2工程の外部送信記録を保持する。旧行はNULLのまま結果照合に限定する。
ALTER TABLE escrow_refund_attempts
    ADD COLUMN payer_dispatch_stage VARCHAR(24) NULL,
    ADD COLUMN stripe_transfer_reversal_id VARCHAR(100) NULL,
    ADD CONSTRAINT chk_escrow_refund_payer_dispatch CHECK (
        (payer_dispatch_stage IS NULL AND stripe_transfer_reversal_id IS NULL)
        OR (payer_dispatch_stage IS NOT NULL AND operation = 'REFUND' AND fee_bearer = 'PAYER' AND (
            (payer_dispatch_stage = 'READY' AND dispatch_started_at IS NULL AND stripe_transfer_reversal_id IS NULL)
            OR (payer_dispatch_stage = 'REVERSAL_DISPATCHED' AND dispatch_started_at IS NOT NULL AND stripe_transfer_reversal_id IS NULL)
            OR (payer_dispatch_stage IN ('REVERSAL_VERIFIED', 'REFUND_DISPATCHED')
                AND dispatch_started_at IS NOT NULL AND stripe_transfer_reversal_id IS NOT NULL
                AND stripe_transfer_reversal_id <> '')
        ))
    );
