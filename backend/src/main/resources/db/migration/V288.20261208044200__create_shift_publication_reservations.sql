-- CMP-261203-1416: 予算処理の終端が永続化するまで、公開変更と競合する試行を親ごとに1件に制限する。
-- 中止の先着と終端の再送を照合できるよう、親がなくても終端を保持する。親への外部キーは設けない。
CREATE TABLE shift_publication_reservations (
    id BINARY(16) NOT NULL COMMENT '予算側が発行した試行ID',
    shift_schedule_id BIGINT UNSIGNED NOT NULL,
    publication_generation BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    active_shift_schedule_id BIGINT UNSIGNED GENERATED ALWAYS AS (
        CASE WHEN state = 'ACTIVE' THEN shift_schedule_id ELSE NULL END
    ) STORED,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uq_shift_publication_reservations_active_schedule_id UNIQUE (active_shift_schedule_id),
    CONSTRAINT chk_shift_publication_reservations_state CHECK (state IN ('ACTIVE', 'COMMITTED', 'ABORTED')),
    CONSTRAINT chk_shift_publication_reservations_generation CHECK (publication_generation >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='シフト公開世代の予算処理予約と終端';
