package com.mannschaft.app.landing.repository;

import com.mannschaft.app.landing.dto.PublicStatsResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

/** ランディングページの公開統計を、既存の JPA トランザクションで集計する。 */
@Repository
public class PublicStatsRepository {

    // 各領域の公開ビューは一行の件数を返す。単一 SELECT で同じスナップショットを読む。
    private static final String COUNTS_SQL = """
            SELECT user_count.total AS total_users,
                   team_count.total AS total_teams,
                   organization_count.total AS total_organizations
            FROM v_auth_landing_active_user_count user_count
            CROSS JOIN v_team_landing_team_count team_count
            CROSS JOIN v_organization_landing_organization_count organization_count
            """;

    @PersistenceContext
    private EntityManager entityManager;

    public PublicStatsResponse readCounts() {
        var counts = (Object[]) entityManager.createNativeQuery(COUNTS_SQL).getSingleResult();
        return PublicStatsResponse.builder()
                .totalUsers(((Number) counts[0]).longValue())
                .totalTeams(((Number) counts[1]).longValue())
                .totalOrganizations(((Number) counts[2]).longValue())
                .countryBreakdown(null)
                .build();
    }
}
