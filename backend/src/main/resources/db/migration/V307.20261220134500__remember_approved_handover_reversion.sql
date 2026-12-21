ALTER TABLE billing_payer_handover_requests
    ADD COLUMN cleanup_revert_approval_id BINARY(16),
    ADD COLUMN cleanup_revert_subscription_ref VARCHAR(255),
    ADD COLUMN cleanup_revert_customer_ref VARCHAR(255),
    ADD COLUMN cleanup_revert_quote_hash VARCHAR(64);
