-- 秘密鍵や署名済み token は保存せず、再送時に同じ URL を復元する材料だけ保持する。
ALTER TABLE billing_checkout_approval_attempts
    ADD COLUMN return_success_nonce VARCHAR(36) NULL,
    ADD COLUMN return_cancel_nonce VARCHAR(36) NULL,
    ADD COLUMN return_signing_key_id VARCHAR(128) NULL,
    ADD COLUMN return_base_url VARCHAR(1024) NULL,
    ADD COLUMN return_issued_at TIMESTAMP(6) NULL,
    ADD COLUMN return_expires_at TIMESTAMP(6) NULL;
