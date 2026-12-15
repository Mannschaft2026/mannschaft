CREATE TABLE notification_credit_card_registrations (
    id BINARY(16) NOT NULL PRIMARY KEY,
    organization_id BIGINT UNSIGNED NOT NULL,
    actor_id BIGINT UNSIGNED NOT NULL,
    ownership VARCHAR(20) NOT NULL,
    consent_version VARCHAR(100) NOT NULL,
    stripe_customer_id VARCHAR(200) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    stripe_setup_id VARCHAR(200) CHARACTER SET ascii COLLATE ascii_bin NULL,
    saved_card_id BINARY(16) NULL,
    expires_at DATETIME(6) NOT NULL,
    cancelled BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uq_ncs_registration_setup (stripe_setup_id),
    INDEX idx_ncs_registration_actor (organization_id, actor_id, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
