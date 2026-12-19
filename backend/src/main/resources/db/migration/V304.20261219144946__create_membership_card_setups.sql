CREATE TABLE membership_card_setups (
    approval_id BINARY(16) NOT NULL,
    setup_intent_id VARCHAR(100) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    session_hash CHAR(64) NOT NULL,
    stripe_customer_id VARCHAR(100) NOT NULL,
    previous_payment_method_id VARCHAR(64),
    confirmed_payment_method_id VARCHAR(64),
    expires_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_membership_card_setups_intent (setup_intent_id),
    KEY idx_membership_card_setups_user (user_id),
    CONSTRAINT fk_membership_card_setup_customer FOREIGN KEY (stripe_customer_id)
        REFERENCES stripe_customers (stripe_customer_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
