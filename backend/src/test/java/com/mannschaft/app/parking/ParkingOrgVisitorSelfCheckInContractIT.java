package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261209-0440 試練（ORGANIZATION スコープ）: 来場者予約の予約者本人によるチェックイン・完了と、その可否設定の API 契約。
 *
 * <p>共通の受け入れ条件は {@link AbstractParkingVisitorSelfCheckInContractIT}。
 * 本クラスは組織固有のスコープ作成・URL のみを与える。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261209-0440 来場者予約の本人チェックイン・完了（ORGANIZATION・試練）")
class ParkingOrgVisitorSelfCheckInContractIT extends AbstractParkingVisitorSelfCheckInContractIT {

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
        return "pksc-org";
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
}
