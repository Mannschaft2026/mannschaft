package com.mannschaft.app.parking;

import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/** CMP-261124-2330 試練（組織スコープ）: 駐車場統計の認可契約。共通部は {@link AbstractParkingStatsAccessContractIT}。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-2330 駐車場統計の認可（ORGANIZATION・試練）")
class ParkingOrgStatsAccessContractIT extends AbstractParkingStatsAccessContractIT {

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
        return "pkstat-org";
    }

    @Autowired
    private OrganizationRepository organizationRepository;

    @Override
    protected Long insertScope(String name) {
        return organizationRepository.saveAndFlush(OrganizationEntity.builder()
                .slug("s-" + shortUuid()).name(name).orgType(OrganizationEntity.OrgType.OTHER)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(true).build()).getId();
    }
}
