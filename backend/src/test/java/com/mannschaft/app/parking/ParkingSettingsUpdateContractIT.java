package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261209-0503 試練（TEAM スコープ）: 駐車場設定の更新の権限の API 契約。
 *
 * <p>共通の受け入れ条件は {@link AbstractParkingSettingsUpdateContractIT}。
 * 本クラスはチーム固有のスコープ作成・URL のみを与える。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261209-0503 駐車場設定の更新（TEAM・試練）")
class ParkingSettingsUpdateContractIT extends AbstractParkingSettingsUpdateContractIT {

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
        return "pkset-team";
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
}
