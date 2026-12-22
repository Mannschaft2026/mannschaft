package com.mannschaft.app.parking;

import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/** CMP-261124-2330 試練（チームスコープ）: 駐車場統計の認可契約。共通部は {@link AbstractParkingStatsAccessContractIT}。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-2330 駐車場統計の認可（TEAM・試練）")
class ParkingStatsAccessContractIT extends AbstractParkingStatsAccessContractIT {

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
        return "pkstat-team";
    }

    @Autowired
    private TeamRepository teamRepository;

    @Override
    protected Long insertScope(String name) {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .slug("s-" + shortUuid()).name(name)
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
    }
}
