ALTER TABLE billing_contracts
    ADD COLUMN initial_card_registration_id BINARY(16),
    ADD KEY idx_bc_dedicated_customer (psp_customer_ref, initial_card_registration_id, deleted_at);

ALTER TABLE billing_payer_handover_requests
    ADD COLUMN first_payment_approval_id BINARY(16),
    ADD COLUMN first_payment_declined_at TIMESTAMP(6);

CREATE TABLE billing_handover_first_payment_attempts (
    id BINARY(16) NOT NULL,
    approval_id BINARY(16) NOT NULL,
    handover_request_id BINARY(16) NOT NULL,
    approved_terms JSON NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL,
    old_period_end TIMESTAMP(6) NOT NULL,
    next_period_start TIMESTAMP(6) NOT NULL,
    old_cancel_submitted_at TIMESTAMP(6),
    first_submitted_at TIMESTAMP(6),
    declined_at TIMESTAMP(6),
    expired_at TIMESTAMP(6),
    paid_stripe_invoice_ref VARCHAR(255),
    PRIMARY KEY (id),
    UNIQUE KEY uk_bhfpa_approval (approval_id),
    KEY idx_bhfpa_handover (handover_request_id),
    CONSTRAINT fk_bhfpa_handover FOREIGN KEY (handover_request_id)
        REFERENCES billing_payer_handover_requests (id) ON DELETE CASCADE,
    CONSTRAINT ck_bhfpa_period CHECK (old_period_end < next_period_start),
    CONSTRAINT ck_bhfpa_result CHECK (
        (paid_stripe_invoice_ref IS NOT NULL) + (declined_at IS NOT NULL) + (expired_at IS NOT NULL) <= 1
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
