package com.mannschaft.app.parking;

import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/** CMP-261202-0040 試練（チームスコープ）: サブリース決済履歴の認可契約。共通部は {@link AbstractParkingSubleasePaymentsAccessContractIT}。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-0040 サブリース決済履歴の認可（TEAM・試練）")
class ParkingSubleasePaymentsAccessContractIT extends AbstractParkingSubleasePaymentsAccessContractIT {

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
        return "pkslp-team";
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
