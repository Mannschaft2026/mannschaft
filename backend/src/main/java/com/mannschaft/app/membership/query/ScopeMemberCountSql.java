package com.mannschaft.app.membership.query;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * スコープ詳細・一覧のメンバー数集計。
 * 夜間の teams.member_count 再集計と同じ候補集合を、取得済みのスコープ ID だけに限定する。
 */
public final class ScopeMemberCountSql {

    private static final String SELECT = """
            SELECT cand.scope_id, COUNT(*)
            FROM (
            """;
    private static final String COUNT_LIVE_USERS = """
            ) cand
            JOIN users u ON u.id = cand.user_id
            WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE'
            GROUP BY cand.scope_id
            """;

    // JPQL では UNION の派生表を集計できないため、1 本の native SQL で重複排除まで行う。
    public static final String TEAM = SELECT + """
                SELECT ur.team_id AS scope_id, ur.user_id
                FROM user_roles ur
                WHERE ur.team_id IN (:scopeIds)
                UNION
                SELECT ms.scope_id, ms.user_id
                FROM memberships ms
                WHERE ms.scope_type = 'TEAM' AND ms.left_at IS NULL AND ms.scope_id IN (:scopeIds)
            """ + COUNT_LIVE_USERS;

    public static final String ORGANIZATION = SELECT + """
                SELECT ur.organization_id AS scope_id, ur.user_id
                FROM user_roles ur
                WHERE ur.organization_id IN (:scopeIds)
                UNION
                SELECT ms.scope_id, ms.user_id
                FROM memberships ms
                WHERE ms.scope_type = 'ORGANIZATION' AND ms.left_at IS NULL AND ms.scope_id IN (:scopeIds)
            """ + COUNT_LIVE_USERS;

    private ScopeMemberCountSql() {
    }

    public static Map<Long, Long> toCountMap(List<Object[]> rows) {
        Map<Long, Long> counts = new HashMap<>();
        for (Object[] row : rows) {
            counts.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        return counts;
    }
}
