-- 未確定アップグレードの取消を、元の契約操作ポインタを維持したまま永続化する。
ALTER TABLE billing_contract_operations
    DROP CHECK chk_bco_kind,
    ADD CONSTRAINT chk_bco_kind CHECK (kind IN (
        'PLAN_CHANGE', 'PLAN_CHANGE_VOID', 'CANCEL', 'RESUME', 'DOWNGRADE_TO_CANCEL',
        'MIGRATION', 'MEMBER_REPRICE', 'REFUND')),
    ADD COLUMN target_change_id BINARY(16) NULL,
    ADD COLUMN cancellation_status VARCHAR(24) NULL,
    ADD CONSTRAINT chk_bco_cancellation_status CHECK (cancellation_status IS NULL OR
        cancellation_status IN ('PROCESSING', 'CANCELLED', 'PAID', 'EXPIRED', 'RETRY_REQUIRED')),
    ADD CONSTRAINT chk_bco_void_target CHECK (
        (kind = 'PLAN_CHANGE_VOID' AND target_change_id IS NOT NULL AND cancellation_status IS NOT NULL)
        OR (kind <> 'PLAN_CHANGE_VOID' AND target_change_id IS NULL AND cancellation_status IS NULL)),
    ADD CONSTRAINT uq_billing_contract_operations_target_change_id UNIQUE (target_change_id),
    ADD INDEX idx_billing_contract_operations_contract_kind_created (contract_id, kind, created_at);
