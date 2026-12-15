CREATE TABLE notification_credit_saved_cards (
    id BINARY(16) NOT NULL PRIMARY KEY,
    organization_id BIGINT UNSIGNED NOT NULL,
    registered_by_user_id BIGINT UNSIGNED NOT NULL,
    stripe_payment_method_id VARCHAR(200) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ownership VARCHAR(20) NOT NULL,
    owner_id BIGINT UNSIGNED NULL,
    state VARCHAR(20) NOT NULL,
    evidence VARCHAR(20) NULL,
    delegated BOOLEAN NULL,
    confirmed_by_user_id BIGINT UNSIGNED NULL,
    confirmed_at DATETIME(6) NULL,
    consent_version VARCHAR(100) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_ncs_card_payment_method (stripe_payment_method_id),
    INDEX idx_ncs_card_org (organization_id, state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
