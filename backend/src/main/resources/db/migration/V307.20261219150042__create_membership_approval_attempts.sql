-- 承認消費と Stripe 起票の間を復旧する。未終端の同一受益者・項目は一件だけ。
CREATE TABLE membership_approval_attempts (
    id BINARY(16) NOT NULL,
    approval_id CHAR(36) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    item_id BIGINT UNSIGNED NOT NULL,
    beneficiary_id BIGINT UNSIGNED NOT NULL,
    actor_id BIGINT UNSIGNED NOT NULL,
    token_hash CHAR(64) NOT NULL,
    snapshot TEXT NOT NULL,
    stage VARCHAR(24) NOT NULL,
    active_slot TINYINT GENERATED ALWAYS AS (CASE WHEN stage IN ('RESERVED', 'CONSUMING', 'AUTHORIZED', 'STARTED', 'CHARGED', 'SUBSCRIBED', 'UNCERTAIN') THEN 1 ELSE NULL END) STORED,
    initial_charge_id VARCHAR(255) NULL,
    subscription_id VARCHAR(255) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    KEY idx_membership_attempt_cleanup (stage, created_at),
    UNIQUE KEY uk_membership_attempt_approval (approval_id),
    UNIQUE KEY uk_membership_attempt_active (operation, item_id, beneficiary_id, active_slot)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
