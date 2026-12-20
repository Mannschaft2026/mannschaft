CREATE TABLE membership_card_setups (
    approval_id BINARY(16) NOT NULL,
    setup_intent_id VARCHAR(100),
    user_id BIGINT UNSIGNED NOT NULL,
    session_hash CHAR(64) NOT NULL,
    requested_customer_id VARCHAR(100),
    stripe_customer_id VARCHAR(100),
    customer_record_id BIGINT UNSIGNED,
    previous_payment_method_id VARCHAR(64),
    confirmed_payment_method_id VARCHAR(64),
    expires_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_membership_card_setups_intent (setup_intent_id),
    KEY idx_membership_card_setups_user (user_id, expires_at),
    CONSTRAINT fk_membership_card_setup_customer FOREIGN KEY (customer_record_id)
        REFERENCES stripe_customers (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
