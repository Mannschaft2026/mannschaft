CREATE TABLE person_reports (
    id BINARY(16) NOT NULL PRIMARY KEY,
    scope_type VARCHAR(20) NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL,
    reporter_user_id BIGINT UNSIGNED NULL,
    target_user_id BIGINT UNSIGNED NULL,
    reason VARCHAR(32) NULL,
    description VARCHAR(1000) NULL,
    status VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    reviewed_at DATETIME(6) NULL,
    active_key VARCHAR(200) GENERATED ALWAYS AS
        (CASE WHEN status = 'OPEN' AND reporter_user_id IS NOT NULL AND target_user_id IS NOT NULL
            THEN CONCAT(scope_type, ':', scope_id, ':', reporter_user_id, ':', target_user_id) ELSE NULL END) STORED,
    UNIQUE KEY uq_person_reports_active (active_key),
    KEY ix_person_reports_scope (scope_type, scope_id, status, created_at, id),
    KEY ix_person_reports_reporter (reporter_user_id),
    KEY ix_person_reports_target (target_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE person_report_history (
    id BINARY(16) NOT NULL PRIMARY KEY,
    report_id BINARY(16) NOT NULL,
    actor_user_id BIGINT UNSIGNED NULL,
    action VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    KEY ix_person_report_history_report (report_id, created_at, id),
    KEY ix_person_report_history_actor (actor_user_id),
    CONSTRAINT fk_person_report_history_report FOREIGN KEY (report_id) REFERENCES person_reports(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
