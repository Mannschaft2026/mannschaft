package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261124-2329 試練（TEAM）: サブリース申込の車両所有検証・代理入力の API 契約。
 * 共通の受け入れ条件（AC1〜AC5）は {@link AbstractParkingSubleaseVehicleOwnershipContractIT}。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-2329 サブリース申込の車両所有検証（TEAM・試練）")
class ParkingSubleaseVehicleOwnershipContractIT extends AbstractParkingSubleaseVehicleOwnershipContractIT {

    @Override
    protected String scopeType() {
        return "TEAM";
    }

    @Override
    protected String urlSegment() {
        return "teams";
    }

    @Override
    protected String emailPrefix() {
        return "pksl-team";
    }

    @Override
    protected Long insertScope(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /** チームスコープでは、scopeA のチームを ACTIVE に加盟させた親組織を同意書の有効範囲にする。 */
    @Override
    protected Long prepareConsentOrganization(Long scopeId) {
        Long organizationId = insertOrganization("PKSL-TEAM-PARENT-" + shortUuid());
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:teamId, :orgId, 'ACTIVE', NOW(), NOW())")
                .setParameter("teamId", scopeId)
                .setParameter("orgId", organizationId)
                .executeUpdate();
        return organizationId;
    }
}
