-- 既存の試行は NULL のまま。新規操作の読み取りは NULL を拒否する。
ALTER TABLE billing_plan_approval_attempts ADD COLUMN approved_details_json JSON NULL;
