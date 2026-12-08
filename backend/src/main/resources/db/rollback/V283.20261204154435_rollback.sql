-- CMP-261203-2043 V283.20261204154435 ロールバック手順（手動実行用、Flyway 自動実行されない）
-- 配置場所: db/rollback/ 配下は Flyway スキャン対象外であり、手動コピー＆実行のテンプレートとして使用する。
--
-- ⚠ 破壊的変更: user_cancel_intent_id 列（利用者の期末解約の発行意図）を削除する。
--   意図が残っている行（Stripe へ発行済みで DB 確定前に失敗・停止した契約）は、列を落とすと
--   「Stripe は期末解約・DB は予約なし」のずれを USER で確定する手がかりを失い、由来不明の警報
--   （会費契約[STRIPE_DB_DRIFT]）と区別できなくなる。落とす前に
--   SELECT id FROM membership_subscriptions WHERE user_cancel_intent_id IS NOT NULL;
--   が空であることを確認すること（残っていれば日次整合バッチの完了を待つか、Stripe の状態を確かめて手で揃える）。
--   旧バイナリはこの列を読み書きしないので、列を落としても旧バイナリは動く。

ALTER TABLE membership_subscriptions
    DROP COLUMN user_cancel_intent_id;
