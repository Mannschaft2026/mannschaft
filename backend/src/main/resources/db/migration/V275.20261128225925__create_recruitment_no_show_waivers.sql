-- #3503 欠席免除の確定原本と、集計対象から除外した NO_SHOW ごとの永続リンクを作成する。
-- 操作者、対象者、スコープ、NO_SHOW の識別子は、参照元の行が削除されても保持する。
CREATE TABLE recruitment_no_show_waivers (
    id                       BINARY(16)      NOT NULL,
    scope_type               ENUM('TEAM', 'ORGANIZATION') NOT NULL,
    scope_id                 BIGINT UNSIGNED NOT NULL,
    scope_closure_generation BIGINT          NOT NULL,
    actor_user_id            BIGINT UNSIGNED NOT NULL,
    target_user_id           BIGINT UNSIGNED NOT NULL,
    created_at               DATETIME(6)     NOT NULL,
    reason                   TEXT           NULL,
    selected_count           INT            NOT NULL,
    outcome                  ENUM('LIFTED', 'CONTINUES', 'LIFTED_WITH_REMAINING_RESTRICTION') NOT NULL,
    actual_lift              BOOLEAN        NOT NULL,
    qualifying_release       BOOLEAN        NOT NULL,
    repeat_alert_requested   BOOLEAN        NOT NULL,
    prior_qualifying_count   INT            NOT NULL,
    penalty_evidence         JSON           NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_rnsw_scope_generation (scope_type, scope_id, scope_closure_generation, id),
    INDEX idx_rnsw_target_history (target_user_id, created_at, id),
    INDEX idx_rnsw_pair_actual_lift (actor_user_id, target_user_id, actual_lift, created_at, id),
    INDEX idx_rnsw_pair_qualifying (actor_user_id, target_user_id, qualifying_release, created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE recruitment_no_show_waiver_records (
    id                BINARY(16)      NOT NULL,
    waiver_id         BINARY(16)      NOT NULL,
    no_show_record_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_rnswr_record (no_show_record_id),
    INDEX idx_rnswr_waiver (waiver_id),
    CONSTRAINT fk_rnswr_waiver FOREIGN KEY (waiver_id) REFERENCES recruitment_no_show_waivers (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE recruitment_user_penalties
    MODIFY COLUMN lift_reason ENUM('AUTO_EXPIRED', 'ADMIN_MANUAL', 'DISPUTE_REVOKED', 'NO_SHOW_WAIVER') NULL,
    ADD INDEX idx_rup_legacy_manual_latest (user_id, lifted_by, lift_reason, lifted_at);

INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'MANAGE_RECRUITMENT_PENALTIES', '募集の欠席処分の免除', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL WHERE NOT EXISTS (
    SELECT 1 FROM permissions WHERE name = 'MANAGE_RECRUITMENT_PENALTIES'
);
