ALTER TABLE billing_contracts
    ADD COLUMN initial_card_registration_id BINARY(16),
    ADD KEY idx_bc_dedicated_customer (psp_customer_ref, initial_card_registration_id, deleted_at);

ALTER TABLE billing_payer_handover_requests
    ADD COLUMN first_payment_approval_id BINARY(16),
    ADD COLUMN first_payment_declined_at TIMESTAMP(6);

CREATE TABLE billing_handover_first_payment_attempts (
    approval_id BINARY(16) NOT NULL,
    handover_request_id BINARY(16) NOT NULL,
    approved_terms JSON NOT NULL,
    approved_at TIMESTAMP(6) NOT NULL,
    old_period_end TIMESTAMP(6) NOT NULL,
    next_period_start TIMESTAMP(6) NOT NULL,
    old_cancel_submitted_at TIMESTAMP(6),
    first_submitted_at TIMESTAMP(6),
    outcome VARCHAR(24) NOT NULL,
    paid_stripe_invoice_ref VARCHAR(255),
    PRIMARY KEY (approval_id),
    KEY idx_bhfpa_handover (handover_request_id),
    CONSTRAINT fk_bhfpa_handover FOREIGN KEY (handover_request_id)
        REFERENCES billing_payer_handover_requests (id) ON DELETE CASCADE,
    CONSTRAINT ck_bhfpa_period CHECK (old_period_end < next_period_start),
    CONSTRAINT ck_bhfpa_paid_invoice CHECK ((outcome = 'PAID') = (paid_stripe_invoice_ref IS NOT NULL)),
    CONSTRAINT ck_bhfpa_outcome CHECK (outcome IN ('AWAITING_PAYMENT', 'DECLINED', 'PAID', 'EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
