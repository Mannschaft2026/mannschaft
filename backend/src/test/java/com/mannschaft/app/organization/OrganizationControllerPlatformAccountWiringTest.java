package com.mannschaft.app.organization;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.supporter.dto.BulkApproveRequest;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.organization.controller.OrganizationController;
import com.mannschaft.app.organization.dto.CreateOrganizationRequest;
import com.mannschaft.app.organization.dto.OrganizationResponse;
import com.mannschaft.app.organization.service.OrganizationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.GENERAL_USER;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.OTHER_GENERAL_USER;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.PLATFORM_USER;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.assertForbiddenAsPlatformAccount;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.authenticateAs;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.clearAuthentication;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.realPolicy;
import static com.mannschaft.app.role.service.PlatformAccountWiringSupport.servicePassingThrough;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link OrganizationController} の運営アカウント所属禁止の配線試験（戦役 Z-A PR2 再検分指摘 1a）。
 *
 * <p>本物の {@link PlatformAccountAffiliationPolicy}（運営ロールの存在判定だけモック）で、
 * 「一般利用者は通る」「運営アカウントは 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN」を確かめる。
 * 承認系は<b>申請者の ID</b>を判定していること（操作者の ID ではないこと）まで確かめる。
 * 方式の詳細は {@code PlatformAccountWiringSupport}。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OrganizationController 運営アカウント所属禁止の配線")
class OrganizationControllerPlatformAccountWiringTest {

    @Spy
    private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy = realPolicy();
    @Mock
    private OrganizationService organizationService;
    @Mock
    private SupporterService supporterService;
    /** CMP-261010-1128: follow の事前検査（閲覧者として通す）。 */
    @Mock
    private com.mannschaft.app.common.SupporterEntryAccessGate supporterEntryAccessGate;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ContentVisibilityChecker contentVisibilityChecker;

    @InjectMocks
    private OrganizationController controller;

    @AfterEach
    void tearDown() {
        clearAuthentication();
    }

    @Test
    @DisplayName("組織作成: 一般利用者は通り、運営アカウントは 403")
    @SuppressWarnings("unchecked")
    void createOrganization() {
        ApiResponse<OrganizationResponse> ok = mock(ApiResponse.class);
        CreateOrganizationRequest req = new CreateOrganizationRequest("組織", "COMPANY", null, null, null, null, null);
        authenticateAs(GENERAL_USER);
        doAnswer(servicePassingThrough(ok, GENERAL_USER)).when(organizationService).createOrganization(any(), any());
        assertThat(controller.createOrganization(req).getStatusCode().value()).isEqualTo(201);

        authenticateAs(PLATFORM_USER);
        doAnswer(servicePassingThrough(ok, PLATFORM_USER)).when(organizationService).createOrganization(any(), any());
        assertForbiddenAsPlatformAccount(() -> controller.createOrganization(req));
    }

    @Test
    @DisplayName("サポーター申請（フォロー）: 一般利用者は通り、運営アカウントは 403")
    @SuppressWarnings("unchecked")
    void follow() {
        ApiResponse<FollowStatusResponse> ok = mock(ApiResponse.class);
        when(supporterEntryAccessGate.requireViewerOrEntryEligible(any(), any(), any()))
                .thenReturn(com.mannschaft.app.common.SupporterEntryAccessGate.ApplicantAccess.VIEWER);
        authenticateAs(GENERAL_USER);
        doAnswer(servicePassingThrough(ok, GENERAL_USER)).when(supporterService).follow(any(), any(), any());
        assertThat(controller.followOrganization("slug").getStatusCode().value()).isEqualTo(201);

        authenticateAs(PLATFORM_USER);
        doAnswer(servicePassingThrough(ok, PLATFORM_USER)).when(supporterService).follow(any(), any(), any());
        assertForbiddenAsPlatformAccount(() -> controller.followOrganization("slug"));
    }

    @Test
    @DisplayName("サポーター個別承認: 操作者（一般の管理者）ではなく申請者を判定する")
    void approveJudgesApplicant() {
        authenticateAs(GENERAL_USER);
        when(supporterService.findApplicantProjection(any(), any(), any())).thenReturn(
                com.mannschaft.app.supporter.service.ApplicantProjection.of(java.util.Map.of(1L, OTHER_GENERAL_USER)));
        doAnswer(servicePassingThrough(null, OTHER_GENERAL_USER)).when(supporterService).approve(any(), any(), any(), any());
        assertThat(controller.approveSupporterApplication("slug", 1L).getStatusCode().value()).isEqualTo(204);

        // 申請者が運営アカウント。操作者は一般利用者のまま
        when(supporterService.findApplicantProjection(any(), any(), any())).thenReturn(
                com.mannschaft.app.supporter.service.ApplicantProjection.of(java.util.Map.of(1L, PLATFORM_USER)));
        doAnswer(servicePassingThrough(null, PLATFORM_USER)).when(supporterService).approve(any(), any(), any(), any());
        assertForbiddenAsPlatformAccount(() -> controller.approveSupporterApplication("slug", 1L));
    }

    @Test
    @DisplayName("サポーター一括承認: 申請者全員を判定し、1 人でも運営アカウントなら 403")
    void bulkApproveJudgesAllApplicants() {
        BulkApproveRequest request = mock(BulkApproveRequest.class);
        when(request.getApplicationIds()).thenReturn(List.of(1L, 2L));
        authenticateAs(GENERAL_USER);
        when(supporterService.findApplicantProjection(any(), any(), any())).thenReturn(
                com.mannschaft.app.supporter.service.ApplicantProjection.of(java.util.Map.of(1L, OTHER_GENERAL_USER, 2L, GENERAL_USER)));
        doAnswer(servicePassingThrough(null, OTHER_GENERAL_USER, GENERAL_USER))
                .when(supporterService).bulkApprove(any(), any(), any(), any());
        assertThat(controller.bulkApproveSupporterApplications("slug", request).getStatusCode().value())
                .isEqualTo(204);

        when(supporterService.findApplicantProjection(any(), any(), any())).thenReturn(
                com.mannschaft.app.supporter.service.ApplicantProjection.of(java.util.Map.of(1L, OTHER_GENERAL_USER, 2L, PLATFORM_USER)));
        doAnswer(servicePassingThrough(null, OTHER_GENERAL_USER, PLATFORM_USER))
                .when(supporterService).bulkApprove(any(), any(), any(), any());
        assertForbiddenAsPlatformAccount(() -> controller.bulkApproveSupporterApplications("slug", request));
    }
}
