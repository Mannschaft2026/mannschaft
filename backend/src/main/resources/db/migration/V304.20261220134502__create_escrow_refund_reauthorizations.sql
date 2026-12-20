-- 復旧用の再認証を元の返金試行へ追記し、元承認を保持する。
CREATE TABLE escrow_refund_reauthorizations (
    id BINARY(16) NOT NULL PRIMARY KEY,
    escrow_refund_attempt_id BINARY(16) NOT NULL,
    approval_id BINARY(16) NOT NULL,
    actor_user_id BIGINT UNSIGNED NOT NULL,
    session_hash VARCHAR(64) NULL,
    binding_hash VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_escrow_refund_reauth_approval (approval_id),
    KEY idx_escrow_refund_reauth_attempt (escrow_refund_attempt_id),
    KEY idx_escrow_refund_reauth_actor (actor_user_id),
    CONSTRAINT fk_escrow_refund_reauth_attempt FOREIGN KEY (escrow_refund_attempt_id) REFERENCES escrow_refund_attempts (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
