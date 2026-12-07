package com.mannschaft.app.parking;

import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

/**
 * CMP-261124-2329 試練（TEAM）: サブリース申込の車両所有検証の API 契約。
 * 共通の受け入れ条件（AC1・AC2・AC4）は {@link AbstractParkingSubleaseVehicleOwnershipContractIT}。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-2329 サブリース申込の車両所有検証（TEAM・試練）")
class ParkingSubleaseVehicleOwnershipContractIT extends AbstractParkingSubleaseVehicleOwnershipContractIT {

    @Autowired
    private TeamRepository teamRepository;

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
        return teamRepository.saveAndFlush(ParkingSubleaseTestFixture.team(name)).getId();
    }
}
