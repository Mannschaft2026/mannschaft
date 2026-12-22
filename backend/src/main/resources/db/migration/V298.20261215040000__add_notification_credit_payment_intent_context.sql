-- 手動確認購入を組織・支払手段・承認したログインセッションに束縛する。旧購入は全列 NULL。
ALTER TABLE notification_credit_purchases
    ADD COLUMN saved_card_id BINARY(16) NULL,
    ADD COLUMN payment_method_ref VARCHAR(200) NULL,
    ADD COLUMN payment_session_digest VARCHAR(64) NULL,
    ADD COLUMN payment_confirmation_step INT NULL,
    ADD COLUMN payment_action_digest VARCHAR(64) NULL,
    ADD INDEX idx_ncp_saved_card_status (saved_card_id, payment_status);
