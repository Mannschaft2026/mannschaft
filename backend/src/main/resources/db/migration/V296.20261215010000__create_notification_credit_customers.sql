CREATE TABLE notification_credit_customers (
    id BINARY(16) NOT NULL PRIMARY KEY,
    organization_id BIGINT UNSIGNED NOT NULL,
    stripe_customer_id VARCHAR(255) NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_notification_credit_customer_org UNIQUE (organization_id),
    CONSTRAINT uq_notification_credit_customer_stripe UNIQUE (stripe_customer_id),
    CONSTRAINT uq_notification_credit_customer_key UNIQUE (idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
