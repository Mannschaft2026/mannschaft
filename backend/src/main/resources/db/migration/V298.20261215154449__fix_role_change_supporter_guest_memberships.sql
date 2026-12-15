-- CMP-261212-1852 是正 migration: ロール変更（RoleService#changeRole）が PR-RC（CMP-261124-0159）より前に作った不整合を、
-- PR-RC 後の changeRole が作る形にそろえる。
--
-- 原因: 旧 changeRole は user_roles を変更先のロールへ書き換えるだけで、在籍（memberships.role_kind）は MEMBER のまま残した。
-- 実効ロールの解決（F00.5 §8.3）は所属側の MEMBER を優先するため、SUPPORTER / GUEST へ降格した人がメンバー限定の閲覧権限を
-- 持ち続けた（台帳 CMP-261212-1852 の実機再現）。
--
-- 対象（軍議の検出 SQL。是正後はどちらも 0 件）:
--   A. user_roles の SUPPORTER 行（V60.010 で廃止済み。招待参加由来は V267 で是正済みだが、changeRole 由来は対象外だった）
--      - 在籍中の MEMBER 在籍あり・公開側のスコープ: 旧在籍を TRANSFER で終え、SUPPORTER の在籍を新しい行として作る（F00.5 EC-10）
--      - 在籍中の MEMBER 在籍あり・非公開チーム（MEMBERS_AND_ABOVE）: サポーターは在籍できないので SUPPORTER にせず REMOVED で終える（V294 と同じ）
--      - 在籍中の SUPPORTER 在籍あり: 在籍はそのまま（行だけ消す）
--      - 在籍中の在籍なし（退会済みなど）: 在籍は作らない（行だけ消す。新しい応援者を作らない。early_release A3-4）
--      いずれも SUPPORTER 行は消す（SUPPORTER は在籍だけで表す）
--   B. user_roles の GUEST 行と在籍中の在籍が並ぶもの（GUEST は在籍を持たない）: 在籍を TRANSFER で終える。GUEST 行は残す
--   正常な行（MEMBER 行＋MEMBER 在籍、在籍だけのサポーター、GUEST 行だけ、権限ロール、退会済みの在籍）は変えない。
--
-- 在籍を終えるときの後始末はランタイム（MembershipService#endForRoleKindChange と在籍終了のイベント）と同じ範囲を集合演算で行う:
--   役職の離任（member_positions）・ロールに合わない権限グループ割当（user_permission_groups）・スコープのチャット参加行
--   （chat_channel_members）・個人時間割のチームリンク（personal_timetable_slots）・認可キャッシュ世代・teams.member_count。
--   通知・マイスコープフォルダ・予定の委任などイベント駆動の残りの後始末は行わない（本番に実データが無い。CLAUDE.md・CMP-260826-2129）。
--   チームの在籍を終えるときは effort_share_disposition = 'REVOKED'（MembershipService#dispositionFor と同じ。組織は NULL）。
-- 冪等: 対象は「SUPPORTER 行が残る」「GUEST 行と在籍中の在籍が並ぶ」ものだけで、1 回目でどちらも無くなるので 2 回目以降は何もしない
--   （認可キャッシュ世代も進まない）。
-- 制約: chk_memberships_left_reason・chk_memberships_period・chk_member_positions_period を満たすよう、終了時刻は joined_at・started_at
--   以上にする。新しい在籍の joined_at は、同じ利用者・同じスコープの既存の在籍（履歴を含む）の最大 joined_at より 1 秒後以降にして
--   uq_memberships_history（user_id, scope_type, scope_id, joined_at）に当てない。旧在籍の left_at は新しい在籍の joined_at と同じ時刻にする。
-- 時刻: 生 SQL は UTC_TIMESTAMP()。MySQL は隣接文字列リテラルを連結しないため、文字列リテラルは 1 つずつ書く。

DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_role_row;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_ended;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_grant;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_affected;

-- 対象の user_roles 行（A: SUPPORTER 行すべて。B: 在籍中の在籍と並ぶ GUEST 行）
-- role_code: 1 = SUPPORTER（A）・2 = GUEST（B）。scope_code: 1 = TEAM・2 = ORGANIZATION
CREATE TEMPORARY TABLE tmp_cmp1852_role_row (
    user_role_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    scope_code TINYINT UNSIGNED NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL,
    role_code TINYINT UNSIGNED NOT NULL,
    members_only_team TINYINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_role_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp1852_role_row (user_role_id, user_id, scope_code, scope_id, role_code, members_only_team)
SELECT ur.id, ur.user_id,
       IF(ur.team_id IS NOT NULL, 1, 2),
       COALESCE(ur.team_id, ur.organization_id),
       1,
       IF(EXISTS (SELECT 1 FROM teams t WHERE t.id = ur.team_id AND t.visibility = 'MEMBERS_AND_ABOVE'), 1, 0)
FROM user_roles ur
JOIN roles r ON r.id = ur.role_id AND r.name = 'SUPPORTER'
WHERE (ur.team_id IS NULL) <> (ur.organization_id IS NULL);
INSERT INTO tmp_cmp1852_role_row (user_role_id, user_id, scope_code, scope_id, role_code, members_only_team)
SELECT ur.id, ur.user_id,
       IF(ur.team_id IS NOT NULL, 1, 2),
       COALESCE(ur.team_id, ur.organization_id),
       2,
       IF(EXISTS (SELECT 1 FROM teams t WHERE t.id = ur.team_id AND t.visibility = 'MEMBERS_AND_ABOVE'), 1, 0)
FROM user_roles ur
JOIN roles r ON r.id = ur.role_id AND r.name = 'GUEST'
WHERE (ur.team_id IS NULL) <> (ur.organization_id IS NULL)
  AND EXISTS (
      SELECT 1 FROM memberships m
      WHERE m.user_id = ur.user_id AND m.left_at IS NULL
        AND ((ur.team_id IS NOT NULL AND m.scope_type = 'TEAM' AND m.scope_id = ur.team_id)
          OR (ur.organization_id IS NOT NULL AND m.scope_type = 'ORGANIZATION' AND m.scope_id = ur.organization_id))
  );

-- 終える在籍（A: 在籍中の MEMBER 在籍。B: 在籍中の在籍すべて）
-- next_supporter: 1 = 続けて SUPPORTER の在籍を作る（A・公開側のスコープ）。removed: 1 = REMOVED で終える（A・非公開チーム）
CREATE TEMPORARY TABLE tmp_cmp1852_ended (
    membership_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    scope_code TINYINT UNSIGNED NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL,
    next_supporter TINYINT UNSIGNED NOT NULL,
    removed TINYINT UNSIGNED NOT NULL,
    cut_at DATETIME NOT NULL,
    PRIMARY KEY (membership_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp1852_ended (membership_id, user_id, scope_code, scope_id, next_supporter, removed, cut_at)
SELECT m.id, rr.user_id, rr.scope_code, rr.scope_id,
       IF(rr.role_code = 1 AND rr.members_only_team = 0, 1, 0),
       IF(rr.role_code = 1 AND rr.members_only_team = 1, 1, 0),
       GREATEST(UTC_TIMESTAMP(), (
           SELECT MAX(h.joined_at) + INTERVAL 1 SECOND FROM memberships h
           WHERE h.user_id = m.user_id AND h.scope_type = m.scope_type AND h.scope_id = m.scope_id))
FROM tmp_cmp1852_role_row rr
JOIN memberships m
  ON m.user_id = rr.user_id AND m.left_at IS NULL AND m.scope_id = rr.scope_id
 AND m.scope_type = IF(rr.scope_code = 1, 'TEAM', 'ORGANIZATION')
WHERE rr.role_code = 2 OR m.role_kind = 'MEMBER';

-- 権限グループ割当の付け直し先（利用者・スコープごとに、是正後に合うロール）
-- grant_code: 1 = SUPPORTER・2 = GUEST・0 = どのロールにも合わない（在籍もロールも無くなる人。割当をすべて外す）
CREATE TEMPORARY TABLE tmp_cmp1852_grant (
    user_id BIGINT UNSIGNED NOT NULL,
    scope_code TINYINT UNSIGNED NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL,
    grant_code TINYINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, scope_code, scope_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp1852_grant (user_id, scope_code, scope_id, grant_code)
SELECT rr.user_id, rr.scope_code, rr.scope_id,
       CASE
           WHEN rr.role_code = 2 THEN 2
           WHEN e.membership_id IS NOT NULL AND e.next_supporter = 1 THEN 1
           WHEN e.membership_id IS NULL AND EXISTS (
               SELECT 1 FROM memberships s
               WHERE s.user_id = rr.user_id AND s.left_at IS NULL AND s.role_kind = 'SUPPORTER' AND s.scope_id = rr.scope_id
                 AND s.scope_type = IF(rr.scope_code = 1, 'TEAM', 'ORGANIZATION')) THEN 1
           ELSE 0
       END
FROM tmp_cmp1852_role_row rr
LEFT JOIN tmp_cmp1852_ended e
  ON e.user_id = rr.user_id AND e.scope_code = rr.scope_code AND e.scope_id = rr.scope_id;

-- 認可キャッシュ世代を進めるスコープ
CREATE TEMPORARY TABLE tmp_cmp1852_affected (
    scope_code TINYINT UNSIGNED NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (scope_code, scope_id)
) ENGINE=InnoDB;
INSERT IGNORE INTO tmp_cmp1852_affected (scope_code, scope_id)
SELECT DISTINCT rr.scope_code, rr.scope_id FROM tmp_cmp1852_role_row rr;

INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, updated_at)
SELECT UUID_TO_BIN(UUID()), IF(a.scope_code = 1, 'TEAM', 'ORGANIZATION'), a.scope_id, 1, UTC_TIMESTAMP(3)
FROM tmp_cmp1852_affected a
ON DUPLICATE KEY UPDATE generation = generation + 1, updated_at = UTC_TIMESTAMP(3);

-- 1. 終える在籍の現役役職を離任させる（在籍の終了より前。ランタイムは同一 TX のリスナーで離任する）
UPDATE member_positions mp
JOIN tmp_cmp1852_ended e ON e.membership_id = mp.membership_id
SET mp.ended_at = GREATEST(e.cut_at, mp.started_at)
WHERE mp.ended_at IS NULL;

-- 2. 在籍を終える（A の公開側・B は TRANSFER、A の非公開チームは REMOVED）
UPDATE memberships m
JOIN tmp_cmp1852_ended e ON e.membership_id = m.id
SET m.left_at = e.cut_at,
    m.leave_reason = IF(e.removed = 1, 'REMOVED', 'TRANSFER'),
    m.effort_share_disposition = IF(m.scope_type = 'TEAM', 'REVOKED', NULL),
    m.updated_at = UTC_TIMESTAMP()
WHERE m.left_at IS NULL;

-- 3. SUPPORTER の在籍を新しい行として作る（A・公開側のスコープ。在籍中の行が無いときだけ）
INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at)
SELECT e.user_id, IF(e.scope_code = 1, 'TEAM', 'ORGANIZATION'), e.scope_id, 'SUPPORTER', e.cut_at,
       UTC_TIMESTAMP(), UTC_TIMESTAMP()
FROM tmp_cmp1852_ended e
WHERE e.next_supporter = 1
  AND NOT EXISTS (
      SELECT 1 FROM memberships a
      WHERE a.user_id = e.user_id AND a.left_at IS NULL AND a.scope_id = e.scope_id
        AND a.scope_type = IF(e.scope_code = 1, 'TEAM', 'ORGANIZATION'));

-- 4. 是正後のロールに合わない権限グループ割当を外す（RolePermissionCleanupService#removeMismatched と同じ条件）
DELETE upg FROM user_permission_groups upg
JOIN permission_groups pg ON pg.id = upg.group_id
JOIN tmp_cmp1852_grant g
  ON g.user_id = upg.user_id
 AND ((g.scope_code = 1 AND pg.team_id = g.scope_id) OR (g.scope_code = 2 AND pg.organization_id = g.scope_id))
WHERE g.grant_code = 0
   OR (g.grant_code = 1 AND pg.target_role <> 'SUPPORTER')
   OR (g.grant_code = 2 AND pg.target_role <> 'GUEST');

-- 5. 在籍を終えた利用者のスコープのチャット参加行（ChatMembershipRevokeListener と同じ種別）
DELETE cm FROM chat_channel_members cm
JOIN chat_channels c ON c.id = cm.channel_id
JOIN tmp_cmp1852_ended e ON e.user_id = cm.user_id
WHERE (e.scope_code = 1 AND c.team_id = e.scope_id AND c.channel_type IN ('TEAM_PUBLIC', 'TEAM_PRIVATE'))
   OR (e.scope_code = 2 AND c.organization_id = e.scope_id AND c.channel_type IN ('ORG_PUBLIC', 'ORG_PRIVATE'));

-- 6. チームの在籍を終えた利用者の個人時間割のチームリンク（PersonalTimetableSlotRepository#unlinkTeamForOwner と同じ 3 列）
UPDATE personal_timetable_slots s
JOIN personal_timetables pt ON pt.id = s.personal_timetable_id
JOIN tmp_cmp1852_ended e ON e.user_id = pt.user_id AND e.scope_code = 1 AND e.scope_id = s.linked_team_id
SET s.linked_team_id = NULL, s.linked_timetable_id = NULL, s.linked_slot_id = NULL, s.updated_at = UTC_TIMESTAMP()
WHERE pt.deleted_at IS NULL;

-- 7. SUPPORTER 行を消す（A。GUEST 行は残す）
DELETE ur FROM user_roles ur
JOIN tmp_cmp1852_role_row rr ON rr.user_role_id = ur.id
WHERE rr.role_code = 1;

-- 8. teams.member_count の再集計（是正したチームだけ）。V294・TeamRepository#countLiveMembers と同じ条件:
--    user_roles ∪ 在籍中の memberships のうち、生存している ACTIVE な利用者の人数。論理削除済みチームは更新しない
UPDATE teams t
JOIN tmp_cmp1852_affected a ON a.scope_code = 1 AND a.scope_id = t.id
LEFT JOIN (
    SELECT cand.team_id AS team_id, COUNT(*) AS live_count
    FROM (
        SELECT ur.team_id AS team_id, ur.user_id AS user_id FROM user_roles ur WHERE ur.team_id IS NOT NULL
        UNION
        SELECT ms.scope_id AS team_id, ms.user_id AS user_id FROM memberships ms
        WHERE ms.scope_type = 'TEAM' AND ms.left_at IS NULL
    ) cand
    JOIN users u ON u.id = cand.user_id
    WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE'
    GROUP BY cand.team_id
) live ON live.team_id = t.id
SET t.member_count = COALESCE(live.live_count, 0)
WHERE t.deleted_at IS NULL;

DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_affected;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_grant;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_ended;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp1852_role_row;
