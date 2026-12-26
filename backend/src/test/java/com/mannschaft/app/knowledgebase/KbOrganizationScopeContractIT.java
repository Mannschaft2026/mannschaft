package com.mannschaft.app.knowledgebase;

import com.mannschaft.app.membership.domain.ScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;

/** CMP-261227-0646: 組織のナレッジベース（{@code /api/v1/organizations/{orgId}/knowledge-base/…}）の契約と認可。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0646: 組織のナレッジベースの契約と認可（AC-7 と AC-1〜AC-26）")
class KbOrganizationScopeContractIT extends AbstractKbScopeContractIT {

    @Override
    ScopeType scopeType() {
        return ScopeType.ORGANIZATION;
    }
}
