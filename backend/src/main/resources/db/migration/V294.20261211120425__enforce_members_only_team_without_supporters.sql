-- CMP-261124-0159 是正 migration: 非公開チーム（teams.visibility = 'MEMBERS_AND_ABOVE'）に残るサポーター・ゲストの在籍・資格を外す。
-- 業務仕様は F01.2 04「CMP-261124-0159 是正 migration」。ランタイムの非公開化フロー（TeamVisibilityTransitionFacade）と同じ範囲を集合演算で行う。
--   対象チーム: 論理削除・アーカイブ済みも含める（復元時に不変条件を崩さないため）
--   冪等: 各文の条件に「在籍中」「GUEST 行が存在」「PENDING」「未失効」「有効」を含むため、2 回目以降は 0 件更新になる
--   時刻: 生 SQL は UTC_TIMESTAMP()。memberships / member_positions は期間の整合 CHECK（left_at >= joined_at など）を満たすよう GREATEST で下限を取る
--   通知はしない（本番に実データが無い。実データ投入後に同種の是正が要る場合は業務フロー側で通知する）
--   サポーター数キャッシュ（CMP-261004-1942）はデプロイ手順で該当キーを削除する。認可キャッシュ世代はここで進める
-- MySQL は隣接文字列リテラルを連結しないため、文字列リテラルは 1 つずつ書く。

DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_target_team;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_guest;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_ended_membership;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_removed_user;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_affected_team;

-- 対象チーム
CREATE TEMPORARY TABLE tmp_cmp0159_target_team (
    team_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (team_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp0159_target_team (team_id)
SELECT t.id FROM teams t WHERE t.visibility = 'MEMBERS_AND_ABOVE';

-- 対象チームの GUEST（user_roles。組織スコープの行は含めない）
CREATE TEMPORARY TABLE tmp_cmp0159_guest (
    team_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (team_id, user_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp0159_guest (team_id, user_id)
SELECT DISTINCT ur.team_id, ur.user_id
FROM user_roles ur
JOIN roles r ON r.id = ur.role_id AND r.name = 'GUEST'
JOIN tmp_cmp0159_target_team tt ON tt.team_id = ur.team_id
WHERE ur.organization_id IS NULL;

-- 終える在籍: 在籍中のサポーターと、GUEST の割当が作った在籍（GUEST の付与は MEMBER の在籍を作る・維持する）
CREATE TEMPORARY TABLE tmp_cmp0159_ended_membership (
    membership_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (membership_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp0159_ended_membership (membership_id)
SELECT m.id FROM memberships m
JOIN tmp_cmp0159_target_team tt ON tt.team_id = m.scope_id
WHERE m.scope_type = 'TEAM' AND m.left_at IS NULL AND m.role_kind = 'SUPPORTER';
INSERT IGNORE INTO tmp_cmp0159_ended_membership (membership_id)
SELECT m.id FROM memberships m
JOIN tmp_cmp0159_guest g ON g.team_id = m.scope_id AND g.user_id = m.user_id
WHERE m.scope_type = 'TEAM' AND m.left_at IS NULL;

-- 外す利用者（チーム単位）: 終える在籍の利用者と GUEST
CREATE TEMPORARY TABLE tmp_cmp0159_removed_user (
    team_id BIGINT UNSIGNED NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (team_id, user_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp0159_removed_user (team_id, user_id)
SELECT DISTINCT m.scope_id, m.user_id FROM memberships m
JOIN tmp_cmp0159_ended_membership em ON em.membership_id = m.id
WHERE m.user_id IS NOT NULL;
INSERT IGNORE INTO tmp_cmp0159_removed_user (team_id, user_id)
SELECT g.team_id, g.user_id FROM tmp_cmp0159_guest g;

-- 認可キャッシュ世代を進めるチーム: 外す利用者がいるチームと、未失効の SUPPORTER 招待トークンが残るチーム
CREATE TEMPORARY TABLE tmp_cmp0159_affected_team (
    team_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (team_id)
) ENGINE=InnoDB;
INSERT INTO tmp_cmp0159_affected_team (team_id)
SELECT DISTINCT ru.team_id FROM tmp_cmp0159_removed_user ru;
INSERT IGNORE INTO tmp_cmp0159_affected_team (team_id)
SELECT DISTINCT t.team_id FROM invite_tokens t
JOIN roles r ON r.id = t.role_id AND r.name = 'SUPPORTER'
JOIN tmp_cmp0159_target_team tt ON tt.team_id = t.team_id
WHERE t.revoked_at IS NULL;

INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, updated_at)
SELECT UUID_TO_BIN(UUID()), 'TEAM', at.team_id, 1, UTC_TIMESTAMP(3)
FROM tmp_cmp0159_affected_team at
ON DUPLICATE KEY UPDATE generation = generation + 1, updated_at = UTC_TIMESTAMP(3);

-- 1a. 終える在籍の現役役職を離任させる（在籍の終了より前。MembershipService#leave と同じ順序）
UPDATE member_positions mp
JOIN tmp_cmp0159_ended_membership em ON em.membership_id = mp.membership_id
SET mp.ended_at = GREATEST(UTC_TIMESTAMP(), mp.started_at)
WHERE mp.ended_at IS NULL;

-- 1b. 在籍サポーターと GUEST 由来の在籍の退出（chk_memberships_left_reason・chk_memberships_period を満たす）
UPDATE memberships m
JOIN tmp_cmp0159_ended_membership em ON em.membership_id = m.id
SET m.left_at = GREATEST(UTC_TIMESTAMP(), m.joined_at),
    m.leave_reason = 'REMOVED',
    m.effort_share_disposition = 'REVOKED',
    m.updated_at = UTC_TIMESTAMP()
WHERE m.left_at IS NULL;

-- 1c. 外した利用者のチーム系チャンネルの参加行（TEAM_PUBLIC / TEAM_PRIVATE）
DELETE cm FROM chat_channel_members cm
JOIN chat_channels c ON c.id = cm.channel_id
JOIN tmp_cmp0159_removed_user ru ON ru.team_id = c.team_id AND ru.user_id = cm.user_id
WHERE c.channel_type IN ('TEAM_PUBLIC', 'TEAM_PRIVATE');

-- 1d. 外した利用者のそのチームのパーミッショングループ割当
DELETE upg FROM user_permission_groups upg
JOIN permission_groups pg ON pg.id = upg.group_id
JOIN tmp_cmp0159_removed_user ru ON ru.team_id = pg.team_id AND ru.user_id = upg.user_id;

-- 2. GUEST の除去
DELETE ur FROM user_roles ur
JOIN roles r ON r.id = ur.role_id AND r.name = 'GUEST'
JOIN tmp_cmp0159_target_team tt ON tt.team_id = ur.team_id
WHERE ur.organization_id IS NULL;

-- 3. PENDING 申請の却下
UPDATE supporter_applications sa
JOIN tmp_cmp0159_target_team tt ON tt.team_id = sa.scope_id
SET sa.status = 'REJECTED', sa.updated_at = UTC_TIMESTAMP()
WHERE sa.scope_type = 'TEAM' AND sa.status = 'PENDING';

-- 4. SUPPORTER 招待トークンの無効化（MEMBER のトークンは触らない）
UPDATE invite_tokens t
JOIN roles r ON r.id = t.role_id AND r.name = 'SUPPORTER'
JOIN tmp_cmp0159_target_team tt ON tt.team_id = t.team_id
SET t.revoked_at = UTC_TIMESTAMP()
WHERE t.revoked_at IS NULL;

-- 5. サイネージのアクセストークンの無効化（期限なしを含む。削除済み画面のものも止める）
UPDATE signage_access_tokens sat
JOIN signage_screens s ON s.id = sat.screen_id
JOIN tmp_cmp0159_target_team tt ON tt.team_id = s.scope_id
SET sat.is_active = FALSE, sat.updated_at = UTC_TIMESTAMP()
WHERE s.scope_type = 'TEAM' AND sat.is_active = TRUE;

-- 6. 共有ファイルリンクの無効化（論理削除済みのファイル・フォルダのものを含む）
UPDATE shared_file_links l
JOIN shared_files f ON f.id = l.file_id
JOIN shared_folders d ON d.id = f.folder_id
JOIN tmp_cmp0159_target_team tt ON tt.team_id = d.team_id
SET l.is_active = FALSE
WHERE d.scope_type = 'TEAM' AND l.is_active = TRUE;

-- 7. teams.member_count の再集計（外した利用者がいたチームだけ）。ランタイム（TeamMemberCountListener / TeamRepository#countLiveMembers）と同じ条件:
--    user_roles ∪ 在籍中の memberships のうち、生存している ACTIVE な利用者の人数。論理削除済みチームは更新しない
UPDATE teams t
JOIN (SELECT DISTINCT ru.team_id AS team_id FROM tmp_cmp0159_removed_user ru) rt ON rt.team_id = t.id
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

DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_affected_team;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_removed_user;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_ended_membership;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_guest;
DROP TEMPORARY TABLE IF EXISTS tmp_cmp0159_target_team;
