-- テストスキーマ（ddl-auto: create）に本番 migration 由来のビューを補う（CMP-261201-2347 陣 A3-0）。
-- Hibernate はエンティティからビューを作らないため、create の直後にこのファイルを実行させる
-- （application-test.yml の hibernate.hbm2ddl.import_files。前例は test-schema-fulltext-indexes.sql）。
-- 無いと公開統計 GET /api/v1/public/stats が 5xx になる（閉鎖中の範囲内 API 巡回 IT で検出）。
-- 1 行 1 文で書くこと（既定の SQL 抽出は 1 行を 1 文として扱う）。定義は本番 V278.20261203043800 と一致させる。
CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_auth_landing_active_user_count AS SELECT COUNT(*) AS total FROM users WHERE status = 'ACTIVE' AND deleted_at IS NULL;
CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_team_landing_team_count AS SELECT COUNT(*) AS total FROM teams WHERE deleted_at IS NULL;
CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_organization_landing_organization_count AS SELECT COUNT(*) AS total FROM organizations WHERE deleted_at IS NULL;
