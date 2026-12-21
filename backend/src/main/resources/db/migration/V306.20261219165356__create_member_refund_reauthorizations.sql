-- 元承認・Stripe 試行を保持し、再認証のみ追記する。
CREATE TABLE member_refund_reauthorizations (
    id BINARY(16) NOT NULL PRIMARY KEY,
    member_refund_attempt_id BINARY(16) NOT NULL,
    approval_id BINARY(16) NOT NULL,
    actor_user_id BIGINT UNSIGNED NULL,
    session_hash VARCHAR(64) NULL,
    binding_hash VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_member_refund_reauth_approval (approval_id),
    KEY idx_member_refund_reauth_attempt (member_refund_attempt_id),
    CONSTRAINT fk_member_refund_reauth_attempt FOREIGN KEY (member_refund_attempt_id) REFERENCES member_refund_attempts (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
