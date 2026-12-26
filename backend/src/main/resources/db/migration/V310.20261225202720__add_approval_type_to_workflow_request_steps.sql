-- F05.6 ワークフロー（CMP-261226-0021）: 申請のステップに承認方式（ALL / ANY）を持たせる。
--
-- これまでの判定はテンプレートの現在のステップを見ていたため、提出後にテンプレートを変更・削除すると、進行中の申請の
-- 段数・方式が変わる、または判定できなくなっていた。提出時にテンプレートから写し、以後は申請側の値だけで判定する。
-- 既存の行は、テンプレートの同じ順序のステップの方式で埋める。対応するステップが既に無い行は NULL のまま残し、
-- アプリ側で ALL（全員承認）とみなす。補完は利用者の操作ではないため updated_at は変えない。
ALTER TABLE workflow_request_steps
    ADD COLUMN approval_type VARCHAR(10) NULL
        COMMENT '承認方式（ALL / ANY）。提出時にテンプレートから写す。NULL は補完できなかった旧行（ALL とみなす）'
        AFTER step_order;

UPDATE workflow_request_steps rs
    JOIN workflow_requests r ON r.id = rs.request_id
    JOIN workflow_template_steps ts ON ts.template_id = r.template_id AND ts.step_order = rs.step_order
SET rs.approval_type = ts.approval_type,
    rs.updated_at = rs.updated_at
WHERE rs.approval_type IS NULL;
