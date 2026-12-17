-- CMP-261207-0833（掲載申請モデル PR-S。親 CMP-261206-2032）: チーム／組織ごとのブログ設定。
-- 掲載申請の承認不要設定（publication_auto_approve）を持つ。行が無いスコープは既定値（FALSE）として扱い、
-- スコープ管理者が初めて設定を保存したときに行を作る。旧設定 blog_member_auto_publish（未実装）を置き換える。
-- teams / organizations への外部キーは張らない（クロスドメイン FK 禁止。インデックス＝一意キーのみ）。
CREATE TABLE blog_scope_settings (
    id BINARY(16) NOT NULL,
    team_id BIGINT UNSIGNED NULL,
    organization_id BIGINT UNSIGNED NULL,
    publication_auto_approve BOOLEAN NOT NULL DEFAULT FALSE,
    version INT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uq_bss_team (team_id),
    UNIQUE KEY uq_bss_org (organization_id),
    CONSTRAINT chk_bss_scope_xor CHECK ((team_id IS NULL) <> (organization_id IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
