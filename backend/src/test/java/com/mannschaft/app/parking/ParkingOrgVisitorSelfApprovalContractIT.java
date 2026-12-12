package com.mannschaft.app.parking;

import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261209-0947 試練（ORGANIZATION スコープ）: 来場者予約の自己承認の制限（2026-12-09 マスター裁定）の API 契約。
 *
 * <p>共通の受け入れ条件は {@link AbstractParkingVisitorSelfApprovalContractIT}。
 * 本クラスは組織固有のスコープ作成・URL・親子スコープの fixture のみを与える。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261209-0947 来場者予約の自己承認の制限（ORGANIZATION・試練）")
class ParkingOrgVisitorSelfApprovalContractIT extends AbstractParkingVisitorSelfApprovalContractIT {

    @Override
    protected String scopeType() {
        return "ORGANIZATION";
    }

    @Override
    protected String urlSegment() {
        return "organizations";
    }

    @Override
    protected String emailPrefix() {
        return "pksa-org";
    }

    @Override
    protected Long insertScope(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /** 親子スコープ: スコープ C（組織）の配下チームを作り、その ADMIN を置く。 */
    @Override
    protected Long insertRelatedScopeAdmin(Long organizationId) {
        String name = "PKSA-CHILD-TEAM-" + shortUuid();
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        Long teamId = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
        linkTeamToOrganization(teamId, organizationId);
        return insertAdminOf(ScopeType.TEAM, teamId);
    }
}
