package com.mannschaft.app.membership.query;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * スコープ詳細・一覧のメンバー数集計。
 * 夜間の teams.member_count 再集計と同じ候補集合を、取得済みのスコープ ID だけに限定する。
 *
 * <p>CMP-261124-0159 PR-ALIC-BE（F00 §20.2 規則 9・F01.2 02 メンバー数）: 非公開チーム（{@code MEMBERS_AND_ABOVE}）では
 * 役職付与（{@code user_roles}）だけの人（在籍を失った元管理者・GUEST）を数えない（在籍中の memberships だけ。メンバー一覧と同じ定義）。
 * 在籍のある管理者は memberships 側で数える（UNION で一人一回）。公開側のチームは従来どおり両方を数える。</p>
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
                  AND NOT EXISTS (SELECT 1 FROM teams tv
                                  WHERE tv.id = ur.team_id AND tv.visibility = 'MEMBERS_AND_ABOVE')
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
