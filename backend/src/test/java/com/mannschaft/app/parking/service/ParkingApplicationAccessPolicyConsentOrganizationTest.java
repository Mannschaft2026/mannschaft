package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.entity.ProxyInputConsentScopeEntity.FeatureScope;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ParkingApplicationAccessPolicy#resolveApplicantWithinConsentOrganization} の単体テスト（CMP-261124-2329）。
 * 代理入力の同意書の有効範囲（組織）が申込先に及ばなければ、同意スコープ不足と同じ 403（COMMON_002）にする。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ParkingApplicationAccessPolicy 同意書の組織束縛")
class ParkingApplicationAccessPolicyConsentOrganizationTest {

    private static final Long ACTOR = 200L;
    private static final Long SUBJECT = 100L;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private TeamOrgMembershipQueryService teamOrgMembershipQueryService;

    private ProxyInputContext context;
    private ParkingApplicationAccessPolicy policy;

    @BeforeEach
    void setUp() {
        context = new ProxyInputContext();
        policy = new ParkingApplicationAccessPolicy(accessControlService, context, teamOrgMembershipQueryService);
    }

    private void proxyWithConsentOrg(Long consentOrganizationId) {
        context.activate(SUBJECT, 3L, "PAPER_FORM", "cabinet-A",
                Set.of(FeatureScope.PARKING_APPLICATION), consentOrganizationId);
    }

    private static void assertCommon002(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("COMMON_002"));
    }

    @Test
    @DisplayName("本人操作は同意書を問わず操作者を返す")
    void 本人操作() {
        assertThat(policy.resolveApplicantWithinConsentOrganization("TEAM", 40L, ACTOR)).isEqualTo(ACTOR);
        verifyNoInteractions(teamOrgMembershipQueryService);
    }

    @Test
    @DisplayName("ORGANIZATION: 同意書の組織が申込先の組織なら代理対象者を返す")
    void 組織一致() {
        proxyWithConsentOrg(500L);
        assertThat(policy.resolveApplicantWithinConsentOrganization("ORGANIZATION", 500L, ACTOR)).isEqualTo(SUBJECT);
    }

    @Test
    @DisplayName("ORGANIZATION: 別の組織で承認された同意書は 403（COMMON_002）")
    void 組織不一致は403() {
        proxyWithConsentOrg(600L);
        assertCommon002(() -> policy.resolveApplicantWithinConsentOrganization("ORGANIZATION", 500L, ACTOR));
    }

    @Test
    @DisplayName("TEAM: 対象チームの ACTIVE な親組織に同意書の組織が含まれれば代理対象者を返す")
    void チームの親組織一致() {
        proxyWithConsentOrg(500L);
        given(teamOrgMembershipQueryService.findActiveOrganizationIds(40L)).willReturn(List.of(400L, 500L));
        assertThat(policy.resolveApplicantWithinConsentOrganization("TEAM", 40L, ACTOR)).isEqualTo(SUBJECT);
    }

    @Test
    @DisplayName("TEAM: 対象チームの親組織に同意書の組織が無ければ 403（無所属チームも同じ）")
    void チームの親組織不一致は403() {
        proxyWithConsentOrg(500L);
        given(teamOrgMembershipQueryService.findActiveOrganizationIds(40L)).willReturn(List.of(400L));
        assertCommon002(() -> policy.resolveApplicantWithinConsentOrganization("TEAM", 40L, ACTOR));

        given(teamOrgMembershipQueryService.findActiveOrganizationIds(41L)).willReturn(List.of());
        assertCommon002(() -> policy.resolveApplicantWithinConsentOrganization("TEAM", 41L, ACTOR));
    }

    @Test
    @DisplayName("同意書の組織が無い代理入力（後見切替など）は 403")
    void 同意書の組織なしは403() {
        proxyWithConsentOrg(null);
        assertCommon002(() -> policy.resolveApplicantWithinConsentOrganization("ORGANIZATION", 500L, ACTOR));
    }
}
