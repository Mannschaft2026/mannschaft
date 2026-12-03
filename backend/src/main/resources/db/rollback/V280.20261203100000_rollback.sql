-- CMP-261203-1520 V280.20261203100000 ロールバック手順（手動実行用、Flyway 自動実行されない）
-- 配置場所: db/rollback/ 配下は Flyway スキャン対象外であり、手動コピー＆実行のテンプレートとして使用する。
--
-- ⚠ 破壊的変更: eligibility_cancel_intent_id 列（適格喪失の期末解約の発行意図）を削除する。
--   意図が残っている行（Stripe へ発行済みで DB 確定前に停止した契約）は、列を落とすと
--   「Stripe は期末解約・DB は予約なし」のずれを検出する手がかりを失う。落とす前に
--   SELECT id FROM membership_subscriptions WHERE eligibility_cancel_intent_id IS NOT NULL;
--   が空であることを確認すること。旧バイナリはこの列を読み書きしないので、列を落としても旧バイナリは動く。

ALTER TABLE membership_subscriptions
    DROP COLUMN eligibility_cancel_intent_id;
