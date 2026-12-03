-- CMP-261203-1520: 受益者が適格を失ったら会費契約を期末解約する（マスター裁定 2026-12-03）。
--
-- 期末解約（cancel_at_period_end）は boolean 1 つで「なぜ予約されたか」を区別できない。
-- 退会取消の復旧が「本人の明示解約」を戻してしまわないよう、また利用者画面が
-- 「所属終了により○月○日で終了」と正しく表示できるよう、予約の由来を持たせる。
--   USER             … 払い手本人（または後見保護者）の明示解約。上書きしない
--   PAYER_WITHDRAWAL … 払い手の退会に伴う予約。退会取消で解除される
--   ELIGIBILITY_LOST … 受益者がスコープの適格（所属・会員区分・スコープの存続）を失った。再加入は新規加入
-- cancel_at_period_end=false のときは NULL。既存行の由来は次の migration（V280）が埋める。
-- 本 migration は DDL だけで、DML を含めない（DDL は暗黙コミットされるため、DML を同じ migration に入れると
-- 途中で失敗したときに半端な状態が残る）。
-- 手動ロールバック手順: db/rollback/V279.20261203105100_rollback.sql

ALTER TABLE membership_subscriptions
    ADD COLUMN cancel_reason VARCHAR(32) NULL
        COMMENT '期末解約の由来（USER/PAYER_WITHDRAWAL/ELIGIBILITY_LOST）。cancel_at_period_end=false のときは NULL'
        AFTER cancel_at_period_end,
    ADD CONSTRAINT chk_ms_cancel_reason CHECK (
        cancel_reason IS NULL OR cancel_reason IN ('USER', 'PAYER_WITHDRAWAL', 'ELIGIBILITY_LOST'));
