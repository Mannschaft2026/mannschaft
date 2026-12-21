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

-- 鍵移行のページ進捗。状態遷移を自動開始せず、値や暗号文は保存しない。
CREATE TABLE user_email_rotation_operations (
    id BINARY(16) NOT NULL,
    active_key TINYINT NULL,
    source_epoch BIGINT NOT NULL,
    source_slot CHAR(1) NOT NULL,
    target_slot CHAR(1) NOT NULL,
    phase VARCHAR(32) NOT NULL,
    high_water_id BIGINT UNSIGNED NULL,
    last_committed_id BIGINT UNSIGNED NULL,
    verified_epoch BIGINT NULL,
    verified_count BIGINT UNSIGNED NULL,
    retire_after DATETIME(6) NULL,
    approval_ref VARCHAR(80) NULL,
    promoted_epoch BIGINT NULL,
    retirement_epoch BIGINT NULL,
    discard_slot CHAR(1) NULL,
    rollback_ref VARCHAR(80) NULL,
    legacy_writer_user VARCHAR(32) NULL,
    legacy_writer_host VARCHAR(255) NULL,
    current_writer_user VARCHAR(32) NULL,
    current_writer_host VARCHAR(255) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_user_email_rotation_active UNIQUE (active_key),
    CONSTRAINT chk_user_email_rotation_active CHECK (active_key IS NULL OR active_key = 1)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
