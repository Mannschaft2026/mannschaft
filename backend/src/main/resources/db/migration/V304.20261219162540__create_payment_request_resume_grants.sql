CREATE TABLE payment_request_resume_grants (
    approval_id BINARY(16) NOT NULL,
    attempt_id BINARY(16) NOT NULL,
    session_hash VARCHAR(128) NOT NULL,
    client_key_hash CHAR(64) NOT NULL,
    PRIMARY KEY (approval_id),
    UNIQUE KEY uk_pr_resume_attempt_key (attempt_id, client_key_hash),
    CONSTRAINT fk_pr_resume_attempt FOREIGN KEY (attempt_id) REFERENCES payment_request_payment_attempts (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
