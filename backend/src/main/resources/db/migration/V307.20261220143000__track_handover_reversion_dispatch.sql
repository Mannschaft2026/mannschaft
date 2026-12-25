ALTER TABLE billing_payer_handover_requests
    ADD COLUMN cleanup_revert_dispatched BOOLEAN NULL,
    ADD COLUMN cleanup_revert_reapproval_required BOOLEAN NULL,
    ADD COLUMN cleanup_revert_next_charge_at DATETIME(6) NULL;
