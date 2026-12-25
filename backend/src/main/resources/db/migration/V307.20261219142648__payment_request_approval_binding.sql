-- 新方式の試行だけ承認と本人セッションを束縛する。旧試行は null のまま再取得不可。
ALTER TABLE payment_request_payment_attempts
    ADD COLUMN approval_id BINARY(16) NULL,
    ADD COLUMN approval_session_hash VARCHAR(128) NULL,
    ADD COLUMN approval_binding_hash CHAR(64) NULL,
    ADD COLUMN approved_charge_snapshot JSON NULL,
    ADD CONSTRAINT uk_pr_attempt_approval UNIQUE (approval_id);
