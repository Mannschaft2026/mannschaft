-- CMP-261211-1354: ADMIN 以外が作成した権限グループと、ADMIN 以外による権限グループの割当を削除する
--
-- 背景:
--   PermissionGroupService は ADMIN 専用権限（5 件の名前一覧）に入らない権限について checkAdminOrAbove しか見ておらず、
--   DEPUTY_ADMIN が MANAGE_SHIFTS・MANAGE_CHARTS 等を含むグループを作って自分へ割り当て、権限を自己付与できた。
--   マスター裁定（2026-12-12）により、権限グループの作成・更新・複製・削除・割当はスコープの ADMIN だけに改めた。
--   既存データは開発用 DB しかなく本番は未構築のため、ADMIN 以外が作成したグループ・ADMIN 以外による割当は削除してよい
--   （マスター裁定 4）。
--
-- 「スコープの ADMIN」の判定:
--   グループの所属スコープ（team_id / organization_id）について、user_roles に ADMIN ロールの行を今持つ利用者。
--   他スコープの ADMIN・DEPUTY_ADMIN・SYSTEM_ADMIN は ADMIN に数えない（アプリの checkScopeAdminOnly と同じくスコープ単位）。
--
-- NULL の扱い:
--   - permission_groups.created_by が NULL のグループは残す。グループ自体は権限を与えず、権限を与えるのは割当であり、
--     割当は下の assigned_by の判定で消える。作成者が不明というだけで、ADMIN が整えたグループと権限の定義を失わせない。
--   - user_permission_groups.assigned_by が NULL の割当は消す（安全側）。割当は権限を実際に与える行で、誰が与えたか
--     確かめられない割当を残すと自己付与の穴が残りうる。ADMIN は画面から割り当て直せる。
--
-- 論理削除済み（deleted_at あり）のグループ:
--   作成者が ADMIN でなければ論理削除済みでも物理削除する（復元・参照の足場を残さない）。作成者が ADMIN なら触らない。
--
-- アーカイブ退避（archived_membership_grants の grant_type = 'PERMISSION_GROUP'）:
--   F14.3 のアーカイブ復元で割当を戻す表。消すグループを指す行と、付与者（granted_by）がグループのスコープの ADMIN でない
--   行（NULL を含む）を消す。復元で穴が戻らないようにするため。grant_type = 'ROLE' の行は対象外。
--
-- クロスドメイン FK は無い（created_by / assigned_by / granted_by は ID 参照）。permission_group_permissions・
-- user_permission_groups は permission_groups への同一ドメイン FK（ON DELETE なし）を持つため、子 → 親の順に消す。
-- 再実行しても対象が無くなるだけで結果は変わらない（冪等）。

CREATE TEMPORARY TABLE tmp_cmp261211_1354_groups (
    id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (id)
);

-- 1. 作成者がスコープの ADMIN でないグループ（作成者 NULL は除く）
INSERT INTO tmp_cmp261211_1354_groups (id)
SELECT g.id
FROM permission_groups g
WHERE g.created_by IS NOT NULL
  AND NOT EXISTS (
      SELECT 1
      FROM user_roles ur
      JOIN roles r ON r.id = ur.role_id
      WHERE r.name = 'ADMIN'
        AND ur.user_id = g.created_by
        AND ((g.team_id IS NOT NULL AND ur.team_id = g.team_id)
          OR (g.organization_id IS NOT NULL AND ur.organization_id = g.organization_id))
  );

-- 2. アーカイブ退避の割当
DELETE a
FROM archived_membership_grants a
LEFT JOIN tmp_cmp261211_1354_groups doomed ON doomed.id = a.grant_ref_id
LEFT JOIN permission_groups g ON g.id = a.grant_ref_id
WHERE a.grant_type = 'PERMISSION_GROUP'
  AND (doomed.id IS NOT NULL
    OR (g.id IS NOT NULL
      AND (a.granted_by IS NULL
        OR NOT EXISTS (
            SELECT 1
            FROM user_roles ur
            JOIN roles r ON r.id = ur.role_id
            WHERE r.name = 'ADMIN'
              AND ur.user_id = a.granted_by
              AND ((g.team_id IS NOT NULL AND ur.team_id = g.team_id)
                OR (g.organization_id IS NOT NULL AND ur.organization_id = g.organization_id))
        ))));

-- 3. 割当: 消すグループへの割当と、割当者がグループのスコープの ADMIN でない割当（NULL を含む）
DELETE upg
FROM user_permission_groups upg
JOIN permission_groups g ON g.id = upg.group_id
LEFT JOIN tmp_cmp261211_1354_groups doomed ON doomed.id = upg.group_id
WHERE doomed.id IS NOT NULL
   OR upg.assigned_by IS NULL
   OR NOT EXISTS (
       SELECT 1
       FROM user_roles ur
       JOIN roles r ON r.id = ur.role_id
       WHERE r.name = 'ADMIN'
         AND ur.user_id = upg.assigned_by
         AND ((g.team_id IS NOT NULL AND ur.team_id = g.team_id)
           OR (g.organization_id IS NOT NULL AND ur.organization_id = g.organization_id))
   );

-- 4. 消すグループの権限行
DELETE pgp
FROM permission_group_permissions pgp
JOIN tmp_cmp261211_1354_groups doomed ON doomed.id = pgp.group_id;

-- 5. 消すグループ（論理削除済みを含む）
DELETE g
FROM permission_groups g
JOIN tmp_cmp261211_1354_groups doomed ON doomed.id = g.id;

DROP TEMPORARY TABLE tmp_cmp261211_1354_groups;
