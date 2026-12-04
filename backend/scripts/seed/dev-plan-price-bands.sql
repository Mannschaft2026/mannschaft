-- ============================================================
-- 開発・検証専用 seed: PLAN の仮価格帯（BASIC/FULL × USER/TEAM/ORG）
-- ------------------------------------------------------------
-- ★本番には流さない★ このファイルは Flyway の locations
--   （classpath:db/migration / classpath:db/migration-baseline）の外、かつ
--   src/main/resources の外（= jar にも Docker イメージにも入らない）に置いている。
--   投入経路は backend/scripts/seed-e2e-data.js（開発・E2E 用 seed）と、
--   この seed を固定する統合テスト DevPlanPriceBandSeedIT だけである。
--   番人: DevPlanPriceBandSeedPlacementGuardTest。
--
-- 目的: billing_price_band_versions に product_kind='PLAN' の行が無いと、契約投影の
--   changeablePlanKeys が常に空になり、プラン変更 UI に変更先が1つも出ない。
--   開発・検証環境で「変更先が画面に出る」ことを確認できるようにする。
--
-- ★価格は仮★ 金額はすべて開発用の仮置き（DEV-SEED-TENTATIVE）。本番の価格は
--   本番構築（台帳の本番環境構築の行）の際に、運営者の価格改定 API
--   （/api/v1/system-admin/billing/price-revisions）で登録・Stripe 連携して決める。
--
-- ★Stripe Price は実在しない★ stripe_price_ref は 'price_devseed_tentative_*' という
--   架空の値。ACTIVE の band は CHECK（chk_bpbv_active）で stripe_price_ref 必須のため
--   置いているだけで、Stripe 上に対応する Price は無い。よって変更先の「表示」までは
--   確認できるが、見積り・確定（Stripe を呼ぶ）を通すには Stripe テストモードの Price を
--   価格改定 API で別途用意する必要がある。
--
-- べき等性・既存データの尊重:
--   * price_version は「同じ PLAN × product_key × scope_kind の revision が1件も無い」
--     ときだけ入れる。運営者が既に価格改定で revision を作っている環境では何もしない。
--   * band は親 revision がこの seed の固定 ID で存在し、かつ同じ固定 ID の band が
--     まだ無いときだけ入れる（再実行しても重複しない）。
--   * INSERT IGNORE は使わない（CHECK 違反まで警告に化けて握りつぶされるため）。
--
-- 税: 'JP_STANDARD_10'（billing_tax_codes の既存マスタ）から snapshot を作る。
--   税込入力（INCLUSIVE）で、税抜 = floor(税込 × 10000 / (10000 + 税率bp))、
--   税額 = 税込 − 税抜（BillingTaxDerivationService と同じ式）。
--
-- 人数帯: TEAM/ORG は plan_price_bands と同じ 1〜20 / 21〜50 / 51〜100 / 101〜 に揃え、
--   ただし band 1 の下限だけ 0 にしている（memberships を持たない開発用チーム・組織でも
--   人数 0 で帯が引けるようにするため）。USER は人数が常に 1 なので帯は1本。
-- ============================================================

INSERT INTO billing_price_versions
    (id, product_kind, product_key, scope_kind, organization_id, catalog_revision, revision_no,
     status, provision_attempts, effective_from, effective_until, lock_version, created_by,
     creation_source, created_at, updated_at)
SELECT UNHEX(REPLACE(s.id, '-', '')), 'PLAN', s.product_key, s.scope_kind, NULL,
       'DEV-SEED-TENTATIVE', 1, 'ACTIVE', 0, '2025-01-01 00:00:00.000000', NULL, 0, NULL,
       'SYSTEM_BACKFILL', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
FROM (
    SELECT '01938000-0213-7000-8000-000000000001' AS id, 'BASIC' AS product_key, 'USER' AS scope_kind
    UNION ALL SELECT '01938000-0213-7000-8000-000000000002', 'BASIC', 'TEAM'
    UNION ALL SELECT '01938000-0213-7000-8000-000000000003', 'BASIC', 'ORG'
    UNION ALL SELECT '01938000-0213-7000-8000-000000000004', 'FULL', 'USER'
    UNION ALL SELECT '01938000-0213-7000-8000-000000000005', 'FULL', 'TEAM'
    UNION ALL SELECT '01938000-0213-7000-8000-000000000006', 'FULL', 'ORG'
) s
WHERE NOT EXISTS (
    SELECT 1 FROM billing_price_versions p
    WHERE p.product_kind = 'PLAN' AND p.product_key = s.product_key AND p.scope_kind = s.scope_kind
);

INSERT INTO billing_price_band_versions
    (id, product_kind, product_key, scope_kind, band_no, min_members, max_members, price_version_id,
     stripe_price_ref, currency, input_amount, tax_behavior, tax_code_snapshot, tax_master_snapshot,
     amount_excluding_tax, tax_amount, tax_rate_basis_points, tax_name_snapshot, is_included_in_price,
     amount_including_tax, effective_from, effective_until, status, provision_attempts, lock_version,
     created_by, creation_source, created_at, updated_at)
SELECT UNHEX(REPLACE(b.id, '-', '')), 'PLAN', pv.product_key, pv.scope_kind, b.band_no,
       b.min_members, b.max_members, pv.id,
       CONCAT('price_devseed_tentative_', LOWER(pv.product_key), '_', LOWER(pv.scope_kind), '_', b.band_no),
       'JPY', b.amount, 'INCLUSIVE', tc.code,
       JSON_OBJECT('code', tc.code, 'displayName', tc.display_name,
                   'rateBasisPoints', tc.rate_basis_points, 'stripeTaxCode', tc.stripe_tax_code),
       FLOOR(b.amount * 10000 / (10000 + tc.rate_basis_points)),
       b.amount - FLOOR(b.amount * 10000 / (10000 + tc.rate_basis_points)),
       tc.rate_basis_points, tc.display_name, TRUE,
       b.amount, pv.effective_from, NULL, 'ACTIVE', 0, 0, NULL, 'SYSTEM_BACKFILL',
       CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6)
FROM (
    -- 仮価格（税込・円/月）。上位変更が成り立つよう、同じ scope・人数帯では常に BASIC < FULL。
    SELECT '01938000-0213-7000-8000-000000000101' AS id, '01938000-0213-7000-8000-000000000001' AS version_id,
           1 AS band_no, 1 AS min_members, NULL AS max_members, 500 AS amount
    UNION ALL SELECT '01938000-0213-7000-8000-000000000201', '01938000-0213-7000-8000-000000000002', 1, 0, 20, 1000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000202', '01938000-0213-7000-8000-000000000002', 2, 21, 50, 2000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000203', '01938000-0213-7000-8000-000000000002', 3, 51, 100, 4000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000204', '01938000-0213-7000-8000-000000000002', 4, 101, NULL, 8000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000301', '01938000-0213-7000-8000-000000000003', 1, 0, 20, 2000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000302', '01938000-0213-7000-8000-000000000003', 2, 21, 50, 4000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000303', '01938000-0213-7000-8000-000000000003', 3, 51, 100, 8000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000304', '01938000-0213-7000-8000-000000000003', 4, 101, NULL, 16000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000401', '01938000-0213-7000-8000-000000000004', 1, 1, NULL, 2000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000501', '01938000-0213-7000-8000-000000000005', 1, 0, 20, 3000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000502', '01938000-0213-7000-8000-000000000005', 2, 21, 50, 6000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000503', '01938000-0213-7000-8000-000000000005', 3, 51, 100, 12000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000504', '01938000-0213-7000-8000-000000000005', 4, 101, NULL, 24000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000601', '01938000-0213-7000-8000-000000000006', 1, 0, 20, 6000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000602', '01938000-0213-7000-8000-000000000006', 2, 21, 50, 12000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000603', '01938000-0213-7000-8000-000000000006', 3, 51, 100, 24000
    UNION ALL SELECT '01938000-0213-7000-8000-000000000604', '01938000-0213-7000-8000-000000000006', 4, 101, NULL, 48000
) b
JOIN billing_price_versions pv ON pv.id = UNHEX(REPLACE(b.version_id, '-', ''))
JOIN billing_tax_codes tc
    ON tc.code = 'JP_STANDARD_10' AND tc.enabled = TRUE AND tc.deleted_at IS NULL
   AND tc.valid_from <= pv.effective_from
   AND (tc.valid_until IS NULL OR pv.effective_from < tc.valid_until)
WHERE NOT EXISTS (
    SELECT 1 FROM billing_price_band_versions x WHERE x.id = UNHEX(REPLACE(b.id, '-', ''))
);
