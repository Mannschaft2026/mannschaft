-- F10.9 閲覧記録は退会30日後に「紐付けを断って残す」（マスター決定 2026-12-04）。
-- 本人（target_user_id）と許可（grant_id）の紐付けを外せるよう、2 列を NULL 許容にする。
-- 外した行は運営者・時刻・route・状態・拒否コードを保存期間（1年）まで残す。grant_id の FK は残す（値が入っている間の整合性）。
-- FK は参照アクション（ON DELETE/ON UPDATE）を指定していないので、MySQL 8 の CHECK 制約と両立する。
ALTER TABLE support_access_logs
    MODIFY COLUMN grant_id BINARY(16) NULL COMMENT 'support_access_grants.id(退会30日後の匿名化でNULL)',
    MODIFY COLUMN target_user_id BIGINT UNSIGNED NULL COMMENT '閲覧された本人(users.id・FKなし。退会30日後の匿名化でNULL)';

-- 2 列は「ともに値あり」か「ともに NULL（匿名化済み）」のどちらかだけを許す（片方だけ NULL の行を作らない）。
ALTER TABLE support_access_logs
    ADD CONSTRAINT chk_support_access_logs_grant_target_pair CHECK ((grant_id IS NULL) = (target_user_id IS NULL));

-- 運営者単位の調査（どの運営者がいつ何を見たか）用。匿名化後も operator_user_id は残るため、この索引で引ける。
ALTER TABLE support_access_logs
    ADD KEY idx_support_access_logs_operator_occurred (operator_user_id, occurred_at);
