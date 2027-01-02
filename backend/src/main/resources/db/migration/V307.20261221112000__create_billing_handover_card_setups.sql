CREATE TABLE billing_handover_card_setups (
    id BINARY(16) NOT NULL,
    approval_id BINARY(16) NOT NULL,
    handover_id BINARY(16) NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    session_hash CHAR(64) NOT NULL,
    stripe_customer_id VARCHAR(100),
    setup_intent_id VARCHAR(100),
    payment_method_id VARCHAR(100),
    brand VARCHAR(32),
    last4 CHAR(4),
    confirmed_at TIMESTAMP(6),
    expires_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_bhcs_approval (approval_id),
    UNIQUE KEY uk_billing_handover_setup_customer (stripe_customer_id),
    UNIQUE KEY uk_billing_handover_setup_intent (setup_intent_id),
    KEY idx_billing_handover_setup_lookup (handover_id, user_id, session_hash, confirmed_at, expires_at),
    KEY idx_billing_handover_setup_user (user_id, expires_at),
    CONSTRAINT fk_billing_handover_setup_request FOREIGN KEY (handover_id)
        REFERENCES billing_payer_handover_requests (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
