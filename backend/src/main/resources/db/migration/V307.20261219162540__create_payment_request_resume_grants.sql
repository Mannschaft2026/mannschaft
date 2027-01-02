CREATE TABLE payment_request_resume_grants (
    approval_id BINARY(16) NOT NULL,
    attempt_id BINARY(16) NOT NULL,
    session_hash VARCHAR(128) NOT NULL,
    client_key_hash CHAR(64) NOT NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_pr_resume_attempt_key (attempt_id, client_key_hash),
    CONSTRAINT fk_pr_resume_attempt FOREIGN KEY (attempt_id) REFERENCES payment_request_payment_attempts (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE payment_request_payment_attempts
    ADD COLUMN dispatch_owner_id BINARY(16),
    ADD COLUMN dispatch_expires_at TIMESTAMP(6),
    ADD COLUMN first_stripe_call_at TIMESTAMP(6),
    ADD COLUMN dispatch_stripe_customer VARCHAR(100);
