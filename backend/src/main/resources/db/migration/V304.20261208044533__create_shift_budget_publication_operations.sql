-- 業務実行の終端を保持し、退会者の操作行を消去した後も同じ実行の再開始を禁止する。
CREATE TABLE shift_budget_publication_executions (
    execution_id BINARY(16) NOT NULL,
    shift_schedule_id BIGINT UNSIGNED NOT NULL,
    publication_generation BIGINT NOT NULL,
    planned_slot_ids JSON NULL COMMENT '公開の対象勤務枠ID。NULLは未確定、空配列は対象なし',
    terminal_outcome VARCHAR(10) NULL,
    finished_at DATETIME(6) NULL COMMENT '公開予算の業務実行を閉じた時刻（UTC）',
    PRIMARY KEY (execution_id),
    CONSTRAINT ck_shift_budget_publication_execution_target CHECK (
        shift_schedule_id > 0 AND publication_generation >= 0
    ),
    CONSTRAINT ck_shift_budget_publication_execution_plan CHECK (
        planned_slot_ids IS NULL OR JSON_TYPE(planned_slot_ids) = 'ARRAY'
    ),
    CONSTRAINT ck_shift_budget_publication_execution_outcome CHECK (
        (terminal_outcome IS NULL AND finished_at IS NULL)
        OR (terminal_outcome IS NOT NULL AND terminal_outcome IN ('SUCCEEDED', 'STALE', 'HANDED_OFF')
            AND finished_at IS NOT NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 締め待ちの回収で同じ公開世代・実行を再開するため、遅延記録ごとの対象を保持する。
CREATE TABLE shift_budget_publication_deferral_targets (
    deferral_id BINARY(16) NOT NULL,
    shift_schedule_id BIGINT UNSIGNED NOT NULL,
    publication_generation BIGINT NOT NULL,
    execution_id BINARY(16) NOT NULL,
    PRIMARY KEY (deferral_id),
    CONSTRAINT uq_shift_budget_publication_deferral_execution UNIQUE (execution_id),
    CONSTRAINT ck_shift_budget_publication_deferral_target CHECK (
        shift_schedule_id > 0 AND publication_generation >= 0
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 公開世代の消化・清掃について試行と確定結果を保持し、予約解放を再開できるようにする。
CREATE TABLE shift_budget_publication_operations (
    id BINARY(16) NOT NULL,
    execution_id BINARY(16) NOT NULL,
    shift_schedule_id BIGINT UNSIGNED NOT NULL,
    publication_generation BIGINT NOT NULL,
    operation_kind VARCHAR(8) NOT NULL,
    slot_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    state VARCHAR(9) NOT NULL,
    result JSON NULL,
    touched_at DATETIME(6) NOT NULL COMMENT '試行開始または予約取得時刻（UTC）',
    released_at DATETIME(6) NULL,
    current_key TINYINT GENERATED ALWAYS AS (CASE WHEN state = 'ABORTED' THEN NULL ELSE 1 END) VIRTUAL,
    PRIMARY KEY (id),
    CONSTRAINT uq_shift_budget_publication_operations_execution_key
        UNIQUE (execution_id, shift_schedule_id, publication_generation, operation_kind, slot_id, user_id, current_key),
    INDEX idx_shift_budget_publication_operations_release (released_at, state, id),
    INDEX idx_shift_budget_publication_operations_recovery (state, touched_at, id),
    INDEX idx_shift_budget_publication_operations_user (user_id, execution_id),
    CONSTRAINT ck_shift_budget_publication_operations_key CHECK (
        shift_schedule_id > 0 AND publication_generation >= 0 AND
        ((operation_kind = 'CLEANUP' AND slot_id = 0 AND user_id = 0)
        OR (operation_kind = 'RECORD' AND slot_id > 0 AND user_id > 0)
        OR (operation_kind = 'SLOT' AND slot_id > 0 AND user_id = 0))
    ),
    CONSTRAINT ck_shift_budget_publication_operations_state CHECK (
        (state IN ('PENDING', 'GRANTED') AND result IS NULL AND released_at IS NULL)
        OR (state = 'COMMITTED' AND result IS NOT NULL)
        OR (state = 'ABORTED' AND result IS NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Hibernate共有試験が適用する公開台帳DDLはここまで
-- 公開時の閾値通知・ワークフロー引継ぎを既存の履歴と区別する。
ALTER TABLE budget_threshold_alerts
    ADD COLUMN publication_owned BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN publication_shift_schedule_id BIGINT UNSIGNED NULL,
    ADD COLUMN publication_generation BIGINT NULL,
    ADD COLUMN publication_workflow_template_id BIGINT UNSIGNED NULL,
    ADD CONSTRAINT ck_budget_threshold_publication_context CHECK (
        (publication_owned = FALSE AND publication_shift_schedule_id IS NULL AND publication_generation IS NULL
            AND publication_workflow_template_id IS NULL)
        OR (publication_owned = TRUE AND publication_shift_schedule_id IS NOT NULL AND publication_shift_schedule_id > 0
            AND publication_generation IS NOT NULL AND publication_generation >= 0)
    );
