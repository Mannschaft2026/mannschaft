-- CMP-261224-1218: DEPUTY_ADMIN への MANAGE_CONTENT の既定付与を外す（マスター裁定 2026-12-24）
--
-- 背景:
--   F01.2 は「副管理者は権限グループで委任された権限だけ」と定めるが、V70.017 が DEPUTY_ADMIN × MANAGE_CONTENT を
--   is_default=1 で入れたため、委任の無い副管理者もブログの操作などを API から実行できた。
--   V70.017 は適用済みの環境があるため書き換えない（チェックサムが変わる）。本マイグレーションで行を取り除く。
--   V70.017 の冒頭コメント 3.「DEPUTY_ADMIN へ既定付与」は、本マイグレーションより後は成り立たない。
--
-- 行を is_default=0 にせず削除するのは、V183 / V240 / V268 と同じく「DEPUTY_ADMIN への付与は権限グループに一本化し、
-- role_permissions の行は作らない」に揃えるため。ADMIN の行は変えない。開発ローカルのみのため移行・周知はしない。
DELETE rp FROM role_permissions rp
JOIN roles r ON r.id = rp.role_id
JOIN permissions p ON p.id = rp.permission_id
WHERE r.name = 'DEPUTY_ADMIN'
  AND p.name = 'MANAGE_CONTENT';
