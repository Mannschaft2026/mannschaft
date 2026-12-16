-- CMP-261212-2146: ロール変更 API で作られた「スコープ付き SYSTEM_ADMIN」の user_roles 行を是正する。
--
-- 原因: RoleService#changeRole が変更先 roleId を許可リストで絞っておらず、チーム／組織の ADMIN・DEPUTY_ADMIN が
-- 自分や部員を SYSTEM_ADMIN の roleId に変えられた（チーム・組織・管理ダッシュボードの 3 経路）。できた行は
-- team_id か organization_id が非 NULL の SYSTEM_ADMIN 行で、有効ロールの算出（DefaultAccessControlService
-- #resolveEffectiveRole）は user_roles の名前と priority をそのまま採るので、そのスコープで最強（priority 1）になり
-- hasRoleOrAbove(..., "ADMIN") が真になる。SYSTEM_ADMIN は本来スコープを持たないプラットフォームロール
-- （team_id・organization_id とも NULL）で、スコープ付きの行に正当な用途は無い。
--
-- 是正（元のロールは記録が無く分からないので、権限を上げない側へ倒す）:
--   1. 是正するスコープの認可キャッシュ世代（role_permission_cache_generations）を進める（行を変える前に対象を数える）
--   2. 対象の利用者の当該スコープの権限グループ割当のうち、是正後の有効ロールに合わないものを外す
--      （RolePermissionCleanupService#removeMismatched と同じ。MEMBER 行にする人は target_role が MEMBER 以外、
--      行を消す人はすべて）
--   3. 同じスコープに在籍中の MEMBER の在籍（memberships.role_kind = 'MEMBER'）がある行は、暫定の MEMBER 行に置き換える
--      （ロール変更で MEMBER に戻したときと同じ形。F01.2 03 招待手順 8「暫定で MEMBER 行を作る」。除名・ロール変更が
--      user_roles 行を前提にするため、行を消すと管理者がその部員を除名・変更できなくなる）
--   4. それ以外（在籍なし・退出済み・SUPPORTER の在籍）の行は消す（SUPPORTER は user_roles に行を持たない。V60.010）
--   ADMIN へは戻さない（DEPUTY_ADMIN が作った行もあり、元が ADMIN だったかを区別できない）。元が ADMIN・DEPUTY_ADMIN
--   だった人は、必要ならスコープの ADMIN がロール変更でつけ直す。
--
-- 冪等: 1 回目でスコープ付き SYSTEM_ADMIN 行は無くなるので、再実行しても何も変わらない（世代も進めない）。
-- 本番環境は未構築（CMP-260826-2129）で本番の実データは無い。開発・実機の DB に残った行を是正する。
-- 適用前に対象を控える場合（読み取りだけ）:
--   SELECT ur.* FROM user_roles ur JOIN roles r ON r.id = ur.role_id
--   WHERE r.name = 'SYSTEM_ADMIN' AND (ur.team_id IS NOT NULL OR ur.organization_id IS NOT NULL)

-- 1) 認可キャッシュ世代を進める
INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, updated_at)
SELECT UUID_TO_BIN(UUID()), target.scope_type, target.scope_id, 1, UTC_TIMESTAMP(3)
FROM (
    SELECT DISTINCT
        CASE WHEN ur.team_id IS NOT NULL THEN 'TEAM' ELSE 'ORGANIZATION' END AS scope_type,
        COALESCE(ur.team_id, ur.organization_id) AS scope_id
    FROM user_roles ur
        JOIN roles r ON r.id = ur.role_id AND r.name = 'SYSTEM_ADMIN'
    WHERE ur.team_id IS NOT NULL OR ur.organization_id IS NOT NULL
) AS target
ON DUPLICATE KEY UPDATE generation = generation + 1, updated_at = UTC_TIMESTAMP(3);

-- 2) 是正後の有効ロールに合わない権限グループ割当を外す
DELETE upg
FROM user_permission_groups upg
    JOIN permission_groups pg ON pg.id = upg.group_id
    JOIN user_roles ur
        ON ur.user_id = upg.user_id
        AND ((ur.team_id IS NOT NULL AND pg.team_id = ur.team_id)
          OR (ur.organization_id IS NOT NULL AND pg.organization_id = ur.organization_id))
    JOIN roles r ON r.id = ur.role_id AND r.name = 'SYSTEM_ADMIN'
WHERE (ur.team_id IS NOT NULL OR ur.organization_id IS NOT NULL)
  AND (pg.target_role <> 'MEMBER'
    OR NOT EXISTS (
        SELECT 1
        FROM memberships m
        WHERE m.user_id = ur.user_id
          AND m.left_at IS NULL
          AND m.role_kind = 'MEMBER'
          AND ((m.scope_type = 'TEAM' AND m.scope_id = ur.team_id)
            OR (m.scope_type = 'ORGANIZATION' AND m.scope_id = ur.organization_id))
    ));

-- 3) MEMBER の在籍がある行は暫定の MEMBER 行にする（同じ利用者×スコープの行を置き換えるので uq_user_roles_user_scope は不変）
UPDATE user_roles ur
    JOIN roles r ON r.id = ur.role_id AND r.name = 'SYSTEM_ADMIN'
    JOIN roles member_role ON member_role.name = 'MEMBER'
SET ur.role_id = member_role.id,
    ur.updated_at = UTC_TIMESTAMP()
WHERE (ur.team_id IS NOT NULL OR ur.organization_id IS NOT NULL)
  AND EXISTS (
      SELECT 1
      FROM memberships m
      WHERE m.user_id = ur.user_id
        AND m.left_at IS NULL
        AND m.role_kind = 'MEMBER'
        AND ((m.scope_type = 'TEAM' AND m.scope_id = ur.team_id)
          OR (m.scope_type = 'ORGANIZATION' AND m.scope_id = ur.organization_id))
  );

-- 4) 残ったスコープ付き SYSTEM_ADMIN 行を消す
DELETE ur
FROM user_roles ur
    JOIN roles r ON r.id = ur.role_id AND r.name = 'SYSTEM_ADMIN'
WHERE ur.team_id IS NOT NULL OR ur.organization_id IS NOT NULL;
