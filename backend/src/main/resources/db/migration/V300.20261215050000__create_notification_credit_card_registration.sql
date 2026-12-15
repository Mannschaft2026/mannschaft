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
    INDEX idx_ncs_registration_org (organization_id, actor_id, expires_at),
    INDEX idx_ncs_registration_actor (actor_id, expires_at),
    INDEX idx_ncs_registration_expiry (expires_at, saved_card_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_ncs_card_holder ON notification_credit_saved_cards (owner_id, ownership, state);
CREATE INDEX idx_ncs_card_registrant ON notification_credit_saved_cards (registered_by_user_id, state);

ALTER TABLE notification_credit_saved_cards
    ADD COLUMN registration_consent_version VARCHAR(100) NULL,
    ADD COLUMN revoked_at DATETIME(6) NULL,
    ADD COLUMN revoked_by_user_id BIGINT UNSIGNED NULL,
    ADD COLUMN revocation_reason VARCHAR(40) NULL;
