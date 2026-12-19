-- ⚠ 破壊的変更: 新規予約を停止し、未解放の予約をすべて閉じた後にだけ削除する。
DROP TABLE shift_budget_publication_deferral_targets;
DROP TABLE shift_budget_publication_operations;
DROP TABLE shift_budget_publication_executions;

ALTER TABLE budget_threshold_alerts
    DROP CHECK ck_budget_threshold_publication_context,
    DROP COLUMN publication_workflow_template_id,
    DROP COLUMN publication_generation,
    DROP COLUMN publication_shift_schedule_id,
    DROP COLUMN publication_owned;
