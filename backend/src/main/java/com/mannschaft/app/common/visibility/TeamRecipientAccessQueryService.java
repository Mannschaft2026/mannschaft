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
    public Set<Long> findActiveExplicitAdminsOrSystemAdmins(Long teamId, Collection<Long> userIds) {
        List<Long> ids = normalize(teamId, userIds);
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<?> rows = entityManager.createNativeQuery(
                        "SELECT DISTINCT ur.user_id FROM user_roles ur"
                                + " JOIN roles r ON r.id = ur.role_id"
                                + " JOIN users u ON u.id = ur.user_id"
                                + " WHERE ur.user_id IN (:ids) AND u.deleted_at IS NULL AND u.status = 'ACTIVE'"
                                + " AND ((ur.team_id = :teamId AND ur.organization_id IS NULL"
                                + " AND r.name IN ('ADMIN', 'DEPUTY_ADMIN'))"
                                + " OR (ur.team_id IS NULL AND ur.organization_id IS NULL AND r.name = 'SYSTEM_ADMIN'))")
                .setParameter("teamId", teamId)
                .setParameter("ids", ids)
                .getResultList();
        return rows.stream().map(row -> ((Number) row).longValue()).collect(Collectors.toUnmodifiableSet());
    }

    private static List<Long> normalize(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return userIds.stream().filter(Objects::nonNull).distinct().toList();
    }
}
