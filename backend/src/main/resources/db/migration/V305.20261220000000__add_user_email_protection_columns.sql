-- 旧アプリの書込み停止後に移行処理が検算してから切り替える。旧列はここでは撤去しない。
ALTER TABLE users
    ADD COLUMN email_ciphertext TEXT NULL,
    ADD COLUMN email_lookup VARCHAR(64) NULL,
    ADD COLUMN email_lookup_next VARCHAR(64) NULL,
    ADD CONSTRAINT uq_users_email_lookup_next UNIQUE (email_lookup_next);

-- 照合鍵の設定不一致時に既存利用者を見失わないよう起動前に照合する。
CREATE TABLE user_email_key_metadata (
    singleton_key TINYINT NOT NULL PRIMARY KEY,
    lookup_key_check CHAR(64) NOT NULL,
    active_slot CHAR(1) NOT NULL DEFAULT 'A',
    active_key_id VARCHAR(100) NOT NULL DEFAULT 'legacy-shared',
    migration_state VARCHAR(16) NOT NULL DEFAULT 'SINGLE',
    migration_epoch BIGINT NOT NULL DEFAULT 0,
    pending_key_id VARCHAR(100) NULL,
    pending_key_check CHAR(64) NULL,
    CONSTRAINT chk_user_email_key_metadata_singleton CHECK (singleton_key = 1)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
