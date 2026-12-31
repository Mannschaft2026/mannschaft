-- CMP-261107-2134: 権限カタログへ時間割・チャット管理権限を登録する。
-- ADMIN は既定付与、DEPUTY_ADMIN は権限グループ経由の個別付与とする。

INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'MANAGE_TIMETABLE', '時間割の管理', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_TIMETABLE');

INSERT INTO permissions (name, display_name, scope, created_at, updated_at)
SELECT 'MANAGE_CHAT', 'チャットの管理', 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_CHAT');

INSERT INTO role_permissions (role_id, permission_id, is_default, created_at)
SELECT r.id, p.id, 1, UTC_TIMESTAMP()
FROM roles r
CROSS JOIN permissions p
WHERE r.name = 'ADMIN'
  AND p.name IN ('MANAGE_TIMETABLE', 'MANAGE_CHAT')
  AND NOT EXISTS (
      SELECT 1 FROM role_permissions rp
      WHERE rp.role_id = r.id AND rp.permission_id = p.id
  );

-- DEPUTY_ADMIN には既定付与しない。権限グループによる明示付与だけを許可する。
