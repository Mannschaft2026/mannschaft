-- F07.4: MANAGE_CHARTS パーミッションをカタログへ登録し ADMIN へ自動付与する（CMP-261205-2113 マスター裁可）
--
-- 背景:
--   カルテ（顧客の施術記録・アレルギー・写真）は、これまでチームの MEMBER 以上なら誰でも一覧・詳細・
--   顧客別一覧・経過グラフ・薬剤レシピ・問診票を読め、DEPUTY_ADMIN は無条件に書き込めた（認可漏れ）。
--   カルテの読み書きを「チームの ADMIN、または MANAGE_CHARTS を持つ DEPUTY_ADMIN」に絞る。
--   V268（MANAGE_PARKING）と同型で、ADMIN は自動付与・DEPUTY_ADMIN は権限グループ経由の手動付与とする。
--   既存の DEPUTY_ADMIN は権限が付与されるまでカルテを扱えない（マスター裁可 M-2）。
--   permissions.name は UNIQUE（uq_permissions_name）。scope 列は権限一覧 UI 向けの分類。

-- 1. permissions カタログへ登録（再実行安全）
INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'MANAGE_CHARTS', 'カルテの管理', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_CHARTS');

-- 2. ADMIN へ is_default=1 で自動付与
INSERT INTO role_permissions (role_id, permission_id, is_default, created_at)
SELECT r.id, p.id, 1, UTC_TIMESTAMP()
FROM roles r
CROSS JOIN permissions p
WHERE r.name = 'ADMIN'
  AND p.name = 'MANAGE_CHARTS'
  AND NOT EXISTS (
      SELECT 1 FROM role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_id = p.id
  );

-- 3. DEPUTY_ADMIN には role_permissions 行を作らない（V268 §3・V183 §3 と同じ理由。
--    天井行を置くと個別付与なしの DEPUTY_ADMIN 全員が黙って管理権限を得てしまう）。
--    付与は権限グループ経由に一本化する。
