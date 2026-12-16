-- CMP-261203-2043: 利用者（払い手本人・後見保護者）の期末解約を Stripe へ発行する「意図」を、発行の前に永続化する。
--
-- 従来の解約 API（DELETE /api/v1/membership-subscriptions/{id}）は「Stripe へ cancel_at_period_end=true → DB 保存」の順で、
-- 冪等キーは契約ごとの固定値（sub-cancel-{id}）だった。DB 保存が失敗すると「DB=予約なし／Stripe=予約中」のずれが残り、
-- どこにも意図が残らないため、customer.subscription.updated（会費側は未処理だった）からも日次バッチからも見えなかった。
-- 発行の前にこの列へ意図（UUIDv7）を残しておけば、
--   - 再試行は同じ意図を使い回し、Stripe の冪等キー sub-cancel-{意図} で同じ操作として収束する
--   - updated webhook・日次整合バッチが「意図あり かつ Stripe=予約中」を見て DB を USER で確定できる
--   - 意図も払い手退会の作業行も無いずれは由来不明として警報できる（会費契約[STRIPE_DB_DRIFT]）
-- DB 確定（USER の予約の反映）と同じトランザクションで NULL に戻す。NULL=意図なし。
-- 追加列のみ（NULL 許容・既定なし）で、旧バイナリは読み書きしないため Expand のみで可逆。
-- 本 migration は DDL だけで、DML を含めない。手本: V281（eligibility_cancel_intent_id）。
-- 手動ロールバック手順: db/rollback/V283.20261204154435_rollback.sql

ALTER TABLE membership_subscriptions
    ADD COLUMN user_cancel_intent_id BINARY(16) NULL
        COMMENT '利用者の期末解約を Stripe へ発行する意図（UUIDv7）。発行の前に永続化し、DB 確定で NULL に戻す。Stripe 冪等キー sub-cancel-{意図} の世代'
        AFTER eligibility_cancel_intent_id;
