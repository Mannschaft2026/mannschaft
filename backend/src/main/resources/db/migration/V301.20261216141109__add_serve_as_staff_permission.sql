-- 担当スタッフになれる権限 SERVE_AS_STAFF をカタログへ登録し ADMIN へ自動付与する（CMP-261216-1048 マスター裁定 2026-12-16）
--
-- 背景:
--   カルテ・施術記録の担当者（staff_user_id）になれる人は、チームに MEMBER 種別で在籍する有効な
--   ADMIN / DEPUTY_ADMIN に限られていた。「担当スタッフ」という新しいロールは作らず、権限グループで
--   MEMBER に担当スタッフの資格を渡せるようにする。
--   判定の正本は TeamRecipientAccessQuery#findActiveTeamStaff（native）。チームの MEMBER 向け
--   （target_role='MEMBER'）権限グループ経由でこの権限を持つ人を加える。ADMIN / DEPUTY_ADMIN はこの権限が
--   無くても担当者になれる（担当者の判定は role_permissions を見ない。hasPermission とは別の判定で、
--   在籍・SUPPORTER の条件も加わる）。組織の権限グループは数えない。
--   V288（MANAGE_CHARTS）と同型。permissions.name は UNIQUE（uq_permissions_name）。scope 列は権限一覧 UI 向けの分類。

-- 1. permissions カタログへ登録（再実行安全）
INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'SERVE_AS_STAFF', '担当スタッフになれる', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'SERVE_AS_STAFF');

-- 2. ADMIN へ is_default=1 で自動付与（実効権限一覧の表示を他の権限と揃えるため。担当者の判定には使わない）
INSERT INTO role_permissions (role_id, permission_id, is_default, created_at)
SELECT r.id, p.id, 1, UTC_TIMESTAMP()
FROM roles r
CROSS JOIN permissions p
WHERE r.name = 'ADMIN'
  AND p.name = 'SERVE_AS_STAFF'
  AND NOT EXISTS (
      SELECT 1 FROM role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_id = p.id
  );

-- 3. DEPUTY_ADMIN・MEMBER には role_permissions 行を作らない。
--    MEMBER に天井行を置くと team_role_permissions の上書きで、グループを持たないメンバー全員が黙って
--    hasPermission(SERVE_AS_STAFF)=true になり、担当者の判定（権限グループ経由だけを見る）とずれる。
--    付与は権限グループ（target_role='MEMBER'。DEPUTY_ADMIN 向けにも含められるが、DEPUTY_ADMIN は権限が無くても
--    担当者になれる）経由に一本化する。
