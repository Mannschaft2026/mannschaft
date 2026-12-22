-- CMP-261023-2301. 各領域が公開統計の件数だけを提供する読み取り契約。
-- 3ビューを同じSELECTで読むため、集計中の別トランザクションのコミットを混在させない。
-- SQL SECURITY INVOKER により既存実行者の権限で評価する。ユーザーやレプリカの権限はここで変更しない。
-- 元のテーブルや公開統計の既存リポジトリ呼び出しに影響しないため、接続前に適用できる。
-- MySQLのDDLは暗黙コミットするため、途中失敗後の再実行に備えて各文を再適用可能にする。

CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_auth_landing_active_user_count AS
SELECT COUNT(*) AS total
FROM users
WHERE status = 'ACTIVE' AND deleted_at IS NULL;

-- 非公開・アーカイブ済みの行も、論理削除されていなければ数える。
CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_team_landing_team_count AS
SELECT COUNT(*) AS total
FROM teams
WHERE deleted_at IS NULL;

CREATE OR REPLACE SQL SECURITY INVOKER VIEW v_organization_landing_organization_count AS
SELECT COUNT(*) AS total
FROM organizations
WHERE deleted_at IS NULL;
