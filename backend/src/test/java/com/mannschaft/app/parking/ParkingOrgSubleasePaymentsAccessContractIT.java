package com.mannschaft.app.parking;

import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import org.junit.jupiter.api.DisplayName;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

/** CMP-261202-0040 試練（組織スコープ）: サブリース決済履歴の認可契約。共通部は {@link AbstractParkingSubleasePaymentsAccessContractIT}。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-0040 サブリース決済履歴の認可（ORGANIZATION・試練）")
class ParkingOrgSubleasePaymentsAccessContractIT extends AbstractParkingSubleasePaymentsAccessContractIT {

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
        return "pkslp-org";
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
