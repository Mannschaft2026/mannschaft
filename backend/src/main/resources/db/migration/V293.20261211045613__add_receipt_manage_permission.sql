-- F08.4: RECEIPT_MANAGE パーミッションをカタログへ登録し ADMIN へ自動付与する（CMP-261208-1107 マスター裁定）
--
-- 背景:
--   領収書の管理経路（一覧・詳細・PDF・CSV・ZIP・発行待ちキュー・発行・承認・メール送信等）は、
--   これまで ADMIN/DEPUTY_ADMIN 一律（checkAdminOrAbove）で、TEAM の詳細・PDF は MEMBER・SUPPORTER にも
--   200 を返していた（他人の宛名・住所・金額が見える認可漏れ）。マスター裁定「領収書を確認できるのは、
--   管理者と、権限を委譲された副管理者のみ」に従い、ADMIN と RECEIPT_MANAGE を持つ DEPUTY_ADMIN に絞る。
--   V288（MANAGE_CHARTS）と同型で、ADMIN は自動付与・DEPUTY_ADMIN は権限グループ経由の手動付与とする。
--   既存の DEPUTY_ADMIN は権限が付与されるまで領収書を扱えない。
--   permissions.name は UNIQUE（uq_permissions_name）。scope 列は権限一覧 UI 向けの分類（TEAM・組織の両方で効く。
--   MANAGE_PARKING と同じく 'TEAM' を置く。権限グループには TEAM / ORGANIZATION のどちらでも含められる）。

-- 1. permissions カタログへ登録（再実行安全）
INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'RECEIPT_MANAGE', '領収書の管理', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'RECEIPT_MANAGE');

-- 2. ADMIN へ is_default=1 で自動付与
INSERT INTO role_permissions (role_id, permission_id, is_default, created_at)
SELECT r.id, p.id, 1, UTC_TIMESTAMP()
FROM roles r
CROSS JOIN permissions p
WHERE r.name = 'ADMIN'
  AND p.name = 'RECEIPT_MANAGE'
  AND NOT EXISTS (
      SELECT 1 FROM role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_id = p.id
  );

-- 3. DEPUTY_ADMIN には role_permissions 行を作らない（V288 §3・V268 §3 と同じ理由。
--    天井行を置くと個別付与なしの DEPUTY_ADMIN 全員が黙って領収書の管理権限を得てしまう）。
--    付与は権限グループ経由に一本化する。
