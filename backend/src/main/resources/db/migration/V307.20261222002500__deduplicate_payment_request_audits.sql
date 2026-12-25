-- 既存の月別作成日時パーティションを維持し、決済監査の再配信だけを冪等にする。
ALTER TABLE audit_logs
    ADD COLUMN source_event_id BINARY(16) NULL,
    ADD UNIQUE KEY uq_audit_logs_source_event_created (source_event_id, created_at);
