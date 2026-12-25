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
    public Map<Long, Map<Long, Boolean>> findCurrentMembersByTeam(Collection<Long> teamIds, Collection<Long> userIds) {
        List<Long> teams = distinct(teamIds);
        List<Long> ids = distinct(userIds);
        if (teams.isEmpty() || ids.isEmpty()) {
            return Map.of();
        }
        // 条件は findCurrentMembers と同一（スコープ ID を集合にしただけ）
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT scope_id, user_id, MAX(CASE WHEN role_kind = 'MEMBER' THEN 1 ELSE 0 END) FROM memberships"
                                + " WHERE scope_type = 'TEAM' AND scope_id IN (:teamIds) AND left_at IS NULL"
                                + " AND user_id IN (:ids) GROUP BY scope_id, user_id")
                .setParameter("teamIds", teams)
                .setParameter("ids", ids)
                .getResultList();
        Map<Long, Map<Long, Boolean>> result = new HashMap<>();
        for (Object row : rows) {
            Object[] cols = (Object[]) row;
            result.computeIfAbsent(((Number) cols[0]).longValue(), k -> new HashMap<>())
                    .put(((Number) cols[1]).longValue(), ((Number) cols[2]).intValue() > 0);
        }
        return result;
    }

    @Override
    public Map<Long, Set<Long>> findActiveExplicitAdminsByTeam(Collection<Long> teamIds, Collection<Long> userIds) {
        List<Long> teams = distinct(teamIds);
        List<Long> ids = distinct(userIds);
        if (teams.isEmpty() || ids.isEmpty()) {
            return Map.of();
        }
        // 条件は findActiveExplicitAdmins と同一（チーム ID を集合にしただけ）
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT DISTINCT ur.team_id, ur.user_id FROM user_roles ur"
                                + " JOIN roles r ON r.id = ur.role_id"
                                + " JOIN users u ON u.id = ur.user_id"
                                + " WHERE ur.team_id IN (:teamIds) AND ur.organization_id IS NULL"
                                + " AND r.name IN ('ADMIN', 'DEPUTY_ADMIN')"
                                + " AND u.deleted_at IS NULL AND u.status = 'ACTIVE' AND ur.user_id IN (:ids)")
                .setParameter("teamIds", teams)
                .setParameter("ids", ids)
                .getResultList();
        return toPairMap(rows);
    }

    @Override
    public Map<Long, Set<Long>> findCurrentOrganizationMembers(Collection<Long> organizationIds,
                                                               Collection<Long> userIds) {
        List<Long> orgs = distinct(organizationIds);
        List<Long> ids = distinct(userIds);
        if (orgs.isEmpty() || ids.isEmpty()) {
            return Map.of();
        }
        // 在籍の定義は AccessControlService#listActiveMemberIds（MembershipRepository#findActiveDistinctUserIdsByScope）と同一
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT DISTINCT scope_id, user_id FROM memberships"
                                + " WHERE scope_type = 'ORGANIZATION' AND scope_id IN (:orgIds) AND left_at IS NULL"
                                + " AND user_id IN (:ids)")
                .setParameter("orgIds", orgs)
                .setParameter("ids", ids)
                .getResultList();
        return toPairMap(rows);
    }

    private static Map<Long, Set<Long>> toPairMap(List<?> rows) {
        Map<Long, Set<Long>> result = new HashMap<>();
        for (Object row : rows) {
            Object[] cols = (Object[]) row;
            result.computeIfAbsent(((Number) cols[0]).longValue(), k -> new java.util.HashSet<>())
                    .add(((Number) cols[1]).longValue());
        }
        return result;
    }

    private static List<Long> distinct(Collection<Long> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream().filter(Objects::nonNull).distinct().toList();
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

    /** 在籍条件の集計（アーカイブされていない行が 1 つ以上・SUPPORTER 行が 0）。2 つの判定で共有する。 */
    private static final String ACTIVE_MEMBER_KIND_HAVING =
            " GROUP BY m.user_id"
                    + " HAVING SUM(CASE WHEN m.archived_at IS NULL THEN 1 ELSE 0 END) > 0"
                    + " AND SUM(CASE WHEN m.role_kind = 'SUPPORTER' THEN 1 ELSE 0 END) = 0";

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
