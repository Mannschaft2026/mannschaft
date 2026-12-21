-- CMP-261203-1520（検分指摘 S1/S2）: 適格喪失の期末解約を Stripe へ発行する「意図」を、発行の前に永続化する。
--
-- 従来は Stripe へ cancel_at_period_end=true を発行したあとに DB を確定していたため、Stripe 成功後に DB 確定が
-- 失敗したあと受益者が適格を取り戻すと、DB は予約なしのまま Stripe だけが期末解約となり、予告なしに契約が終わった。
-- 発行の前にこの列へ意図（試行ごとの UUID）を残しておけば、
--   - 適格を取り戻したとき、意図が残っていれば Stripe へ false を発行して揃えられる
--   - Stripe の冪等キーに意図の UUID を使える（契約ごとの固定キーでは、Stripe 側で一度戻したあとの再試行が
--     24 時間は前回の応答の再生になりうる）
-- DB の確定（予約の反映）と同じトランザクションで NULL に戻す。NULL=意図なし。
-- 追加列のみ（NULL 許容・既定なし）で、旧バイナリは読み書きしないため Expand のみで可逆。
-- 本 migration は DDL だけで、DML を含めない。
-- 手動ロールバック手順: db/rollback/V281.20261203105120_rollback.sql

ALTER TABLE membership_subscriptions
    ADD COLUMN eligibility_cancel_intent_id BINARY(16) NULL
        COMMENT '適格喪失の期末解約を Stripe へ発行する意図（試行ごとの UUID）。発行の前に永続化し、DB 確定で NULL に戻す。Stripe 冪等キーの世代'
        AFTER cancel_reason;
