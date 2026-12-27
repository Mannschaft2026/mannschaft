-- CMP-261004-1821: 論理削除と保存を同じ業務TXの行ロックで直列化する技術テーブル。
-- generation は論理削除専用（アーカイブ・解除は含めない）。業務データへのFKは持たず、削除後も行を残す。
-- 主キーは既存の共通UUIDv7採番。排他を共有するキーは scope_kind / scope_id の一意制約。
CREATE TABLE scope_lifecycle_locks (
    id BINARY(16) NOT NULL,
    scope_kind VARCHAR(12) NOT NULL COMMENT 'TEAM / ORGANIZATION',
    scope_id BIGINT UNSIGNED NOT NULL COMMENT 'スコープID（業務ドメインへのFKなし）',
    generation BIGINT NOT NULL DEFAULT 0 COMMENT '論理削除専用世代',
    PRIMARY KEY (id),
    UNIQUE KEY uq_scope_lifecycle_locks_scope (scope_kind, scope_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='スコープ論理削除・保存の共通ロック';
