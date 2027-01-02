-- Permit terminal refund cleanup while retaining the financial record.
ALTER TABLE member_refund_attempts
    MODIFY COLUMN actor_user_id BIGINT UNSIGNED NULL,
    MODIFY COLUMN session_hash VARCHAR(64) NULL,
    MODIFY COLUMN binding_hash VARCHAR(64) NULL;

ALTER TABLE escrow_refund_attempts
    MODIFY COLUMN actor_user_id BIGINT UNSIGNED NULL,
    MODIFY COLUMN session_hash VARCHAR(64) NULL,
    ADD INDEX idx_escrow_refund_attempts_actor_user_id_operation_id (actor_user_id, operation, id);
