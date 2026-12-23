CREATE TABLE member_refund_attempts (
    id BINARY(16) NOT NULL PRIMARY KEY,
    approval_id BINARY(16) NOT NULL,
    member_payment_id BIGINT UNSIGNED NOT NULL,
    payment_item_id BIGINT UNSIGNED NOT NULL,
    actor_user_id BIGINT UNSIGNED NOT NULL,
    session_hash VARCHAR(64) NOT NULL,
    binding_hash VARCHAR(64) NOT NULL,
    stripe_payment_intent_id VARCHAR(100) NOT NULL,
    stripe_charge_id VARCHAR(100) NOT NULL,
    stripe_transfer_id VARCHAR(100) NULL,
    amount_minor BIGINT NOT NULL,
    captured_minor BIGINT NOT NULL,
    refunded_minor BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(16) NOT NULL,
    stripe_refund_id VARCHAR(100) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    active_payment_id BIGINT UNSIGNED GENERATED ALWAYS AS
        (CASE WHEN status = 'FAILED' THEN NULL ELSE member_payment_id END) STORED,
    active_charge_id VARCHAR(100) GENERATED ALWAYS AS
        (CASE WHEN status = 'FAILED' THEN NULL ELSE stripe_charge_id END) STORED,
    UNIQUE KEY uq_member_refund_approval (approval_id),
    UNIQUE KEY uq_member_refund_active_payment (active_payment_id),
    UNIQUE KEY uq_member_refund_active_charge (active_charge_id),
    KEY idx_member_refund_lookup (member_payment_id, status),
    CONSTRAINT chk_member_refund_amount CHECK
        (amount_minor > 0 AND captured_minor > 0 AND refunded_minor >= 0
         AND refunded_minor + amount_minor <= captured_minor),
    CONSTRAINT chk_member_refund_status CHECK (status IN ('RESERVED', 'SENDING', 'SUBMITTED', 'SUCCEEDED', 'FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
