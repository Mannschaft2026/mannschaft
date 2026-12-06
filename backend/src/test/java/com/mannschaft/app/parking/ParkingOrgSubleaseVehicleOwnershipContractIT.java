package com.mannschaft.app.parking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261124-2329 試練（ORGANIZATION）: サブリース申込の車両所有検証・代理入力の API 契約。
 * 共通の受け入れ条件（AC1〜AC5）は {@link AbstractParkingSubleaseVehicleOwnershipContractIT}。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-2329 サブリース申込の車両所有検証（ORGANIZATION・試練）")
class ParkingOrgSubleaseVehicleOwnershipContractIT extends AbstractParkingSubleaseVehicleOwnershipContractIT {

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
        return "pksl-org";
    }

    @Override
    protected Long insertScope(String name) {
        return insertOrganization(name);
    }

    /** 組織スコープでは同意書の有効範囲は申込先の組織そのもの。 */
    @Override
    protected Long prepareConsentOrganization(Long scopeId) {
        return scopeId;
    }
}
