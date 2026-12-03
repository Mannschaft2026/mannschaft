-- CMP-261203-1520 V278.20261203063900 / V279.20261203063910 ロールバック手順（手動実行用、Flyway 自動実行されない）
-- 配置場所: db/rollback/ 配下は Flyway スキャン対象外であり、手動コピー＆実行のテンプレートとして使用する。
--
-- ⚠ 破壊的変更: cancel_reason 列（期末解約の由来）を削除する。ELIGIBILITY_LOST で予約された契約は
--   cancel_at_period_end=1 のまま残るため、列を落とす前に由来の記録が不要であることを確認すること。
--   旧バイナリは cancel_reason を読み書きしないので、列を落としても旧バイナリは動く（Expand のみで可逆）。

ALTER TABLE membership_subscriptions
    DROP CONSTRAINT chk_ms_cancel_reason,
    DROP COLUMN cancel_reason;
