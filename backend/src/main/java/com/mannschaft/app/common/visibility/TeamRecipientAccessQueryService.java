package com.mannschaft.app.common.visibility;

import com.mannschaft.app.common.TeamRecipientAccessQuery;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link TeamRecipientAccessQuery} の実装。各メソッドは native クエリ 1 本だけを撃ち、ユーザー数に比例しない。
 * 読み取り専用（書き込みなし・ロックなし）。
 */
@Service
@Transactional(readOnly = true)
public class TeamRecipientAccessQueryService implements TeamRecipientAccessQuery {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public Map<Long, Boolean> findCurrentMembers(Long teamId, Collection<Long> userIds) {
        List<Long> ids = normalize(teamId, userIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT user_id, MAX(CASE WHEN role_kind = 'MEMBER' THEN 1 ELSE 0 END) FROM memberships"
                                + " WHERE scope_type = 'TEAM' AND scope_id = :teamId AND left_at IS NULL"
                                + " AND user_id IN (:ids) GROUP BY user_id")
                .setParameter("teamId", teamId)
                .setParameter("ids", ids)
                .getResultList();
        Map<Long, Boolean> result = new HashMap<>();
        for (Object row : rows) {
            Object[] cols = (Object[]) row;
            result.put(((Number) cols[0]).longValue(), ((Number) cols[1]).intValue() > 0);
        }
        return result;
    }

    @Override
    public Set<Long> findActiveExplicitAdmins(Long teamId, Collection<Long> userIds) {
        List<Long> ids = normalize(teamId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT DISTINCT ur.user_id FROM user_roles ur"
                                + " JOIN roles r ON r.id = ur.role_id"
                                + " JOIN users u ON u.id = ur.user_id"
                                + " WHERE ur.team_id = :teamId AND ur.organization_id IS NULL"
                                + " AND r.name IN ('ADMIN', 'DEPUTY_ADMIN')"
                                + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE' AND ur.user_id IN (:ids)")
                .setParameter("teamId", teamId)
                .setParameter("ids", ids)
                .getResultList();
        return rows.stream().map(row -> ((Number) row).longValue()).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public Set<Long> findActiveExplicitOrganizationAdmins(Long organizationId, Collection<Long> userIds) {
        List<Long> ids = normalize(organizationId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT DISTINCT ur.user_id FROM user_roles ur"
                                + " JOIN roles r ON r.id = ur.role_id"
                                + " JOIN users u ON u.id = ur.user_id"
                                + " WHERE ur.organization_id = :organizationId AND ur.team_id IS NULL"
                                + " AND r.name IN ('ADMIN', 'DEPUTY_ADMIN')"
                                + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE' AND ur.user_id IN (:ids)")
                .setParameter("organizationId", organizationId)
                .setParameter("ids", ids)
                .getResultList();
        return toIdSet(rows);
    }

    @Override
    public Set<Long> findActiveUsers(Collection<Long> userIds) {
        List<Long> ids = userIds == null ? List.of() : userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT u.id FROM users u WHERE u.id IN (:ids) AND u.deleted_at IS NULL AND u.status = 'ACTIVE'")
                .setParameter("ids", ids)
                .getResultList();
        return toIdSet(rows);
    }

    /**
     * 在籍条件の FROM・WHERE（{@link #findActiveTeamStaff} と {@link #findActiveMemberKindMembers} で共有する）。
     * 在籍（{@code left_at IS NULL} の行）を持ち、本人が有効（未削除かつ ACTIVE）な利用者に絞る。
     */
    private static final String ACTIVE_MEMBERSHIP_FROM_WHERE =
            " FROM memberships m JOIN users u ON u.id = m.user_id"
                    + " WHERE m.scope_type = 'TEAM' AND m.scope_id = :teamId AND m.left_at IS NULL"
                    + " AND m.user_id IN (:ids)"
                    + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE'";

    /** {@link #ACTIVE_MEMBERSHIP_FROM_WHERE} の組織版（スコープだけ ORGANIZATION。在籍・利用者の条件は同じ）。 */
    private static final String ACTIVE_ORGANIZATION_MEMBERSHIP_FROM_WHERE =
            " FROM memberships m JOIN users u ON u.id = m.user_id"
                    + " WHERE m.scope_type = 'ORGANIZATION' AND m.scope_id = :organizationId AND m.left_at IS NULL"
                    + " AND m.user_id IN (:ids)"
                    + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE'";

    /** 在籍条件の集計の条件部（アーカイブされていない行が 1 つ以上・SUPPORTER 行が 0）。集計の向きに依らず共有する。 */
    private static final String ACTIVE_MEMBER_KIND_HAVING_CONDITIONS =
            " HAVING SUM(CASE WHEN m.archived_at IS NULL THEN 1 ELSE 0 END) > 0"
                    + " AND SUM(CASE WHEN m.role_kind = 'SUPPORTER' THEN 1 ELSE 0 END) = 0";

    /** 在籍条件の集計（利用者ごと）。2 つの判定で共有する。 */
    private static final String ACTIVE_MEMBER_KIND_HAVING = " GROUP BY m.user_id" + ACTIVE_MEMBER_KIND_HAVING_CONDITIONS;

    /** {@link #ACTIVE_MEMBERSHIP_FROM_WHERE} の向きを変えたもの（利用者 1 人 × チーム群）。在籍・利用者の条件は同じ。 */
    private static final String ACTIVE_TEAMS_OF_USER_FROM_WHERE =
            " FROM memberships m JOIN users u ON u.id = m.user_id"
                    + " WHERE m.scope_type = 'TEAM' AND m.scope_id IN (:teamIds) AND m.left_at IS NULL"
                    + " AND m.user_id = :userId"
                    + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE'";

    @Override
    public Set<Long> findActiveTeamStaff(Long teamId, Collection<Long> userIds) {
        List<Long> ids = normalize(teamId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        // 在籍条件を満たし、チームの ADMIN / DEPUTY_ADMIN か、削除されていないチームの MEMBER 向け権限グループで
        // SERVE_AS_STAFF を持つ人（CMP-261207-0105・CMP-261216-1048）。組織のグループ・DEPUTY_ADMIN 向けグループは数えない。
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT m.user_id" + ACTIVE_MEMBERSHIP_FROM_WHERE
                                + " AND (m.user_id IN (SELECT ur.user_id FROM user_roles ur"
                                + "   JOIN roles r ON r.id = ur.role_id"
                                + "   WHERE ur.team_id = :teamId AND ur.organization_id IS NULL"
                                + "   AND r.name IN ('ADMIN', 'DEPUTY_ADMIN') AND ur.user_id IN (:ids))"
                                + " OR m.user_id IN (SELECT upg.user_id FROM user_permission_groups upg"
                                + "   JOIN permission_groups pg ON pg.id = upg.group_id"
                                + "   JOIN permission_group_permissions pgp ON pgp.group_id = pg.id"
                                + "   JOIN permissions p ON p.id = pgp.permission_id"
                                + "   WHERE pg.team_id = :teamId AND pg.deleted_at IS NULL"
                                + "   AND pg.target_role = 'MEMBER'"
                                + "   AND p.name = :permissionName AND upg.user_id IN (:ids)))"
                                + ACTIVE_MEMBER_KIND_HAVING)
                .setParameter("teamId", teamId)
                .setParameter("ids", ids)
                .setParameter("permissionName", SERVE_AS_STAFF_PERMISSION)
                .getResultList();
        return toIdSet(rows);
    }

    @Override
    public Set<Long> findActiveMemberKindMembers(Long teamId, Collection<Long> userIds) {
        List<Long> ids = normalize(teamId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        // findActiveTeamStaff からロール・権限の腕を除いたもの（在籍条件は同じ定数を使う。CMP-261216-1048）
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT m.user_id" + ACTIVE_MEMBERSHIP_FROM_WHERE + ACTIVE_MEMBER_KIND_HAVING)
                .setParameter("teamId", teamId)
                .setParameter("ids", ids)
                .getResultList();
        return toIdSet(rows);
    }

    @Override
    public Set<Long> findActiveMemberKindOrganizationMembers(Long organizationId, Collection<Long> userIds) {
        List<Long> ids = normalize(organizationId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        // findActiveMemberKindMembers と同じ在籍条件（同じ集計の定数）を組織のスコープで引く（CMP-261217-1436）
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT m.user_id" + ACTIVE_ORGANIZATION_MEMBERSHIP_FROM_WHERE + ACTIVE_MEMBER_KIND_HAVING)
                .setParameter("organizationId", organizationId)
                .setParameter("ids", ids)
                .getResultList();
        return toIdSet(rows);
    }

    @Override
    public List<Long> findActiveRegularMemberIds(String scopeType, Long scopeId, Long userId) {
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT m.user_id FROM memberships m JOIN users u ON u.id = m.user_id"
                                + " WHERE m.scope_type = :scopeType AND m.scope_id = :scopeId AND m.left_at IS NULL"
                                + " AND (:userId IS NULL OR m.user_id = :userId)"
                                + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE'"
                                + " GROUP BY m.user_id"
                                + " HAVING SUM(CASE WHEN m.role_kind = 'MEMBER' THEN 1 ELSE 0 END) > 0"
                                + " AND SUM(CASE WHEN m.role_kind = 'SUPPORTER' THEN 1 ELSE 0 END) = 0"
                                + " ORDER BY m.user_id")
                .setParameter("scopeType", scopeType)
                .setParameter("scopeId", scopeId)
                .setParameter("userId", userId)
                .getResultList();
        return rows.stream().map(row -> ((Number) row).longValue()).toList();
    }

    @Override
    public Set<Long> findActiveMemberKindTeams(Long userId, Collection<Long> teamIds) {
        List<Long> ids = normalize(userId, teamIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        // findActiveMemberKindMembers と同じ在籍条件（同じ定数）を、利用者 1 人 × チーム群の向きで引く（CMP-261225-0240）
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT m.scope_id" + ACTIVE_TEAMS_OF_USER_FROM_WHERE
                                + " GROUP BY m.scope_id" + ACTIVE_MEMBER_KIND_HAVING_CONDITIONS)
                .setParameter("userId", userId)
                .setParameter("teamIds", ids)
                .getResultList();
        return toIdSet(rows);
    }

    private static Set<Long> toIdSet(List<?> rows) {
        return rows.stream().map(row -> ((Number) row).longValue()).collect(Collectors.toUnmodifiableSet());
    }

    private static List<Long> normalize(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return userIds.stream().filter(Objects::nonNull).distinct().toList();
    }
}
