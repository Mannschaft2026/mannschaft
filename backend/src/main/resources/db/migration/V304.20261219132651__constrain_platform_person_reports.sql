ALTER TABLE person_reports
    ADD CONSTRAINT chk_person_reports_platform_scope CHECK (scope_type <> 'PLATFORM' OR scope_id = 0),
    ADD KEY ix_person_reports_platform_quota (reporter_user_id, scope_type, scope_id, created_at);
