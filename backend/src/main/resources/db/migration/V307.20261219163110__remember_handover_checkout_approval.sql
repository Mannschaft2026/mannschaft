ALTER TABLE billing_payer_handover_requests
    ADD COLUMN checkout_approval_id BINARY(16),
    ADD COLUMN checkout_approval_session VARCHAR(128),
    ADD COLUMN checkout_approval_terms_hash CHAR(64),
    ADD COLUMN checkout_first_reserved_at TIMESTAMP(6),
    ADD UNIQUE KEY uk_handover_checkout_approval (checkout_approval_id);
