-- 同じ支払義務に対する複数承認の並行起票を防ぎ、承認済み試行の再送を照合する。
CREATE TABLE member_payment_approval_attempts (
    id BINARY(16) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    active_obligation VARCHAR(64) NULL,
    payer_user_id BIGINT UNSIGNED NOT NULL,
    beneficiary_user_id BIGINT UNSIGNED NOT NULL,
    payment_item_id BIGINT UNSIGNED NOT NULL,
    session_hash VARCHAR(128) NOT NULL,
    client_key_hash VARCHAR(128) NOT NULL,
    binding_json TEXT NOT NULL,
    snapshot_json TEXT NOT NULL,
    member_payment_id BIGINT UNSIGNED NULL,
    attempt_state VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    sending_started_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_approval_id (approval_id),
    UNIQUE KEY uk_member_payment_active_obligation (active_obligation),
    UNIQUE KEY uk_member_payment_approval_payment (member_payment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
