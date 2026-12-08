-- シフト公開監査の重複抑止。利用者情報を保持しない。
CREATE TABLE shift_budget_publication_audit_receipts (
    id BINARY(16) NOT NULL,
    shift_schedule_id BIGINT UNSIGNED NOT NULL,
    publication_generation BIGINT NOT NULL,
    execution_id BINARY(16) NOT NULL,
    event_type VARCHAR(100) NOT NULL,
    organization_key VARCHAR(22) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_shift_budget_publication_audit (shift_schedule_id, publication_generation, execution_id, event_type, organization_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
