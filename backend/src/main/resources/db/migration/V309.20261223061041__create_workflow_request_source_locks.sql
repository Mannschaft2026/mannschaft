-- CMP-260909-2152 β2: 連携元（source_type, source_id）単位でワークフロー申請の起票・提出再開を直列化するロック行。
-- WorkflowRequestService#startOrResumeForSource が行を作成（既存なら同じ行）して FOR UPDATE で握り、
-- 同じ連携元の生存申請を見てから作成・提出する。既存の workflow_requests には一意制約を付けない（既存重複の恐れ）ため、
-- 重複排除はこのロック行で行う。行は申請の生死に関係なく残す（連携元ごとに 1 行。削除の経路は作らない）。
CREATE TABLE workflow_request_source_locks (
    id BINARY(16) NOT NULL,
    source_type VARCHAR(30) NOT NULL COMMENT '連携元種別（workflow_requests.source_type と同じ語彙）',
    source_id BIGINT UNSIGNED NOT NULL COMMENT '連携元 ID（他ドメインの ID のため FK なし）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uq_wrsl_source (source_type, source_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='ワークフロー申請の連携元ロック（CMP-260909-2152）';
