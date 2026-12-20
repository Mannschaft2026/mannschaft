-- まとめて承認した明細一式と個別の決済試行IDを、部分成功後も復元する。
CREATE TABLE member_payment_batch_approval_attempts (
    id BINARY(16) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    payer_user_id BIGINT UNSIGNED NOT NULL,
    session_hash VARCHAR(128) NOT NULL,
    binding_json TEXT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_batch_approval_id (approval_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE member_payment_batch_approval_lines (
    id BINARY(16) NOT NULL,
    line_id CHAR(36) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    beneficiary_user_id BIGINT UNSIGNED NOT NULL,
    payment_item_id BIGINT UNSIGNED NOT NULL,
    line_json TEXT NOT NULL,
    member_payment_id BIGINT UNSIGNED NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_batch_line_id (line_id),
    UNIQUE KEY uk_member_payment_batch_line (approval_id, beneficiary_user_id, payment_item_id),
    UNIQUE KEY uk_member_payment_batch_result (member_payment_id),
    CONSTRAINT fk_member_payment_batch_line FOREIGN KEY (approval_id)
        REFERENCES member_payment_batch_approval_attempts (approval_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
