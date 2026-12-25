ALTER TABLE billing_payer_handover_requests
    ADD COLUMN cleanup_revert_approver_user_id BIGINT UNSIGNED NULL,
    ADD INDEX idx_bphr_revert_approver (cleanup_revert_approver_user_id);
