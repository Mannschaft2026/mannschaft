package com.mannschaft.app.organization;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.organization.controller.OrganizationController;
import com.mannschaft.app.organization.dto.CreateOrganizationRequest;
import com.mannschaft.app.organization.dto.OrganizationResponse;
import com.mannschaft.app.organization.dto.OrganizationSummaryResponse;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.organization.service.OrganizationRestoreService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.dto.BlockRequest;
import com.mannschaft.app.role.dto.BlockResponse;
import com.mannschaft.app.role.dto.CreateInviteTokenRequest;
import com.mannschaft.app.role.dto.EffectivePermissionsResponse;
import com.mannschaft.app.role.dto.InviteTokenIssuedResponse;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.role.service.InviteService;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.service.SupporterService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link OrganizationController} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrganizationController 単体テスト")
class OrganizationControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 10L;
    private static final String ORG_SLUG = "test-org";

    @Mock private OrganizationService organizationService;
    @Mock private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Mock private OrganizationRestoreService organizationRestoreService;
    @Mock private com.mannschaft.app.organization.service.OrganizationDetailFacade organizationDetailFacade;
    @Mock private com.mannschaft.app.organization.service.OrgTeamListService orgTeamListService;
    @Mock private RoleService roleService;
    @Mock private AccessControlService accessControlService;
    @Mock private InviteService inviteService;
    @Mock private PermissionGroupService permissionGroupService;
    @Mock private BlockService blockService;
    @Mock private SupporterService supporterService;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    /** CMP-261010-1128: follow の事前検査（閲覧者か・入口の資格者か）はこの門が決める。 */
    @Mock private com.mannschaft.app.common.SupporterEntryAccessGate supporterEntryAccessGate;
    @Mock private com.mannschaft.app.member.service.MemberSubtabVisibilityService memberSubtabVisibilityService;
    /** 募集管理の門（CMP-261217-1436。me/permissions の canManageRecruitments。未設定は false）。 */
    @Mock private com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate recruitmentManageAccessGate;

    @InjectMocks
    private OrganizationController controller;

    @BeforeEach
    void setUpSecurityContext() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(USER_ID), null, List.of()));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private OrganizationResponse orgResponse() {
        return OrganizationResponse.builder()
                .id(ORG_SLUG)
                .basicInfo(new OrganizationResponse.OrgBasicInfoDto(
                        "テスト組織", null, null, null))
                .hierarchy(new OrganizationResponse.OrgHierarchyDto("SCHOOL", null))
                .location(new OrganizationResponse.OrgLocationDto("東京都", "渋谷区"))
                .visibility(new OrganizationResponse.OrgVisibilityDto("PUBLIC", "NONE", false))
                .metadata(new OrganizationResponse.OrgMetadataDto(0L, 3, null, null))
                .timestamps(new OrganizationResponse.OrgTimestampsDto(null, LocalDateTime.now()))
                .build();
    }

    @Test
    @DisplayName("createOrganization: 201 Created")
    void createOrganization_201() {
        CreateOrganizationRequest req = new CreateOrganizationRequest(
                "テスト組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", null, null);
        given(organizationService.createOrganization(USER_ID, req)).willReturn(ApiResponse.of(orgResponse()));
        ResponseEntity<ApiResponse<OrganizationResponse>> resp = controller.createOrganization(req);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("createOrganization: 親組織の指定がなければ認可チェックを行わない（正常系の保全）")
    void createOrganization_親なしは認可チェックしない() {
        CreateOrganizationRequest req = new CreateOrganizationRequest(
                "テスト組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", null, null);
        given(organizationService.createOrganization(USER_ID, req)).willReturn(ApiResponse.of(orgResponse()));

        controller.createOrganization(req);

        verify(organizationService, never()).assertOrganizationExists(any());
        verify(accessControlService, never()).checkAdminOrAbove(any(), any(), any());
    }

    @Test
    @DisplayName("createOrganization: 親組織を指定すると実在確認と親組織ADMIN確認を行う")
    void createOrganization_親指定は実在確認とADMIN確認を行う() {
        CreateOrganizationRequest req = new CreateOrganizationRequest(
                "テスト子組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", ORG_ID, null);
        given(organizationService.createOrganization(USER_ID, req)).willReturn(ApiResponse.of(orgResponse()));

        controller.createOrganization(req);

        verify(organizationService).assertOrganizationExists(ORG_ID);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("createOrganization: 親組織のADMINでなければ作成に到達しない")
    void createOrganization_親組織ADMINでなければ作成しない() {
        CreateOrganizationRequest req = new CreateOrganizationRequest(
                "テスト子組織", "SCHOOL", "東京都", "渋谷区", "PUBLIC", ORG_ID, null);
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");

        assertThatThrownBy(() -> controller.createOrganization(req))
                .isInstanceOf(BusinessException.class);

        verify(organizationService, never()).createOrganization(any(), any());
    }

    @Test
    @DisplayName("searchOrganizations: 200 OK")
    void searchOrganizations_200() {
        Pageable pageable = PageRequest.of(0, 10);
        given(organizationService.searchOrganizations("テスト", pageable)).willReturn(
                PagedResponse.of(List.of(new OrganizationSummaryResponse(ORG_SLUG, ORG_SLUG, "テスト", "SCHOOL", "PUBLIC", 1)),
                        new PagedResponse.PageMeta(1L, 0, 10, 1)));
        ResponseEntity<PagedResponse<OrganizationSummaryResponse>> resp = controller.searchOrganizations("テスト", pageable);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("getOrganization: 200 OK（可視性チェック通過時）")
    void getOrganization_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationDetailFacade.getOrganization(ORG_SLUG)).willReturn(ApiResponse.of(orgResponse()));
        assertThat(controller.getOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
    }

    @Test
    @DisplayName("getOrganization: 可視性チェックで拒否されたら例外を伝播（非メンバー→403）")
    void getOrganization_visibilityDenied_throws() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
        assertThatThrownBy(() -> controller.getOrganization(ORG_SLUG))
                .isInstanceOf(BusinessException.class);
        // 可視性で弾かれたら Service の取得本体は呼ばれない
        verify(organizationDetailFacade, org.mockito.Mockito.never()).getOrganization(ORG_SLUG);
    }

    @Test
    @DisplayName("updateOrganization: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void updateOrganization_200() {
        UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                "更新", null, null, null, null, null, null, null, null, 0L);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationDetailFacade.updateOrganization(ORG_ID, req)).willReturn(ApiResponse.of(orgResponse()));
        assertThat(controller.updateOrganization(ORG_SLUG, req).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("updateOrganization: ADMIN/DEPUTY でなければ 403 を送出し更新本体を呼ばない")
    void updateOrganization_403_whenNotAdmin() {
        UpdateOrganizationRequest req = new UpdateOrganizationRequest(
                "更新", null, null, null, null, null, null, null, null, 0L);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        assertThatThrownBy(() -> controller.updateOrganization(ORG_SLUG, req))
                .isInstanceOf(BusinessException.class);
        verify(organizationDetailFacade, org.mockito.Mockito.never()).updateOrganization(ORG_ID, req);
    }

    @Test
    @DisplayName("deleteOrganization: 204 No Content（checkAdminOrAbove を必ず呼ぶ）")
    void deleteOrganization_204() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.deleteOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        verify(organizationService).deleteOrganization(ORG_ID, USER_ID);
    }

    @Test
    @DisplayName("getMembers: 200 OK（可視性チェック通過時）")
    void getMembers_200() {
        Pageable pageable = PageRequest.of(0, 10);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationService.getMembers(ORG_ID, pageable)).willReturn(
                PagedResponse.of(List.of(new MemberResponse(USER_ID, "テスト", null, "ADMIN", LocalDateTime.now())),
                        new PagedResponse.PageMeta(1L, 0, 10, 1)));
        var response = controller.getMembers(ORG_SLUG, pageable);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().getData()).singleElement()
                .satisfies(member -> assertThat(member.getPermissionGroups()).isNull());
        verify(permissionGroupService, never()).findAssignedGroupsByUser(any(), any(), any());
        verify(contentVisibilityChecker).assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
    }

    @Test
    @DisplayName("getMembers: 管理者には同じ組織の割当と元のページ情報を返す")
    void getMembersIncludesScopedAssignmentsForAuthorizedViewer() {
        Pageable pageable = PageRequest.of(1, 3);
        var originalMeta = new PagedResponse.PageMeta(7L, 1, 3, 3);
        var members = List.of(
                new MemberResponse(11L, "deputy", null, "DEPUTY_ADMIN", null),
                new MemberResponse(12L, "member", null, "MEMBER", null),
                new MemberResponse(13L, "admin", null, "ADMIN", null));
        var assigned = new MemberResponse.PermissionGroupRef(50L, "org group");
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationService.getMembers(ORG_ID, pageable))
                .willReturn(PagedResponse.of(members, originalMeta));
        given(accessControlService.isAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        given(permissionGroupService.findAssignedGroupsByUser(ORG_ID, "ORGANIZATION", List.of(11L, 12L, 13L)))
                .willReturn(Map.of(11L, List.of(assigned), 13L, List.of(assigned)));

        var result = controller.getMembers(ORG_SLUG, pageable).getBody();

        assertThat(result.getMeta()).isSameAs(originalMeta);
        assertThat(result.getData()).extracting(MemberResponse::getUserId).containsExactly(11L, 12L, 13L);
        assertThat(result.getData()).extracting(MemberResponse::getPermissionGroups)
                .containsExactly(List.of(assigned), List.of(), List.of());
    }

    @Test
    @DisplayName("getMembers: 匿名には割当を載せない")
    void getMembersDoesNotLoadAssignmentsForAnonymousViewer() {
        SecurityContextHolder.clearContext();
        Pageable pageable = PageRequest.of(0, 10);
        var original = PagedResponse.of(List.of(new MemberResponse(11L, "member", null, "MEMBER", null)),
                new PagedResponse.PageMeta(1L, 0, 10, 1));
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationService.getMembers(ORG_ID, pageable)).willReturn(original);

        assertThat(controller.getMembers(ORG_SLUG, pageable).getBody()).isSameAs(original);
        verify(permissionGroupService, never()).findAssignedGroupsByUser(any(), any(), any());
        verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
    }

    @Test
    @DisplayName("getMembers: 空ページでは割当を問い合わせない")
    void getMembersDoesNotLoadAssignmentsForEmptyPage() {
        Pageable pageable = PageRequest.of(2, 10);
        PagedResponse<MemberResponse> original =
                PagedResponse.of(List.of(), new PagedResponse.PageMeta(15L, 2, 10, 2));
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationService.getMembers(ORG_ID, pageable)).willReturn(original);

        assertThat(controller.getMembers(ORG_SLUG, pageable).getBody()).isSameAs(original);
        verify(permissionGroupService, never()).findAssignedGroupsByUser(any(), any(), any());
    }

    @Test
    @DisplayName("getMembers: 可視性チェックで拒否されたらメンバー一覧を取得しない（非メンバー列挙の遮断）")
    void getMembers_visibilityDenied_throws() {
        Pageable pageable = PageRequest.of(0, 10);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
        assertThatThrownBy(() -> controller.getMembers(ORG_SLUG, pageable))
                .isInstanceOf(BusinessException.class);
        verify(organizationService, org.mockito.Mockito.never()).getMembers(ORG_ID, pageable);
    }

    @Test
    @DisplayName("getMembers: CMP-260919-1140 一覧タブの外側の門（min_role）で拒否されたらメンバー一覧を取得しない")
    void getMembers_subtabGateDenied_throws() {
        Pageable pageable = PageRequest.of(0, 10);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(memberSubtabVisibilityService)
                .assertViewable(USER_ID, com.mannschaft.app.dashboard.ScopeType.ORGANIZATION, ORG_ID,
                        com.mannschaft.app.member.MemberSubtabKey.MEMBER_LIST);
        assertThatThrownBy(() -> controller.getMembers(ORG_SLUG, pageable))
                .isInstanceOf(BusinessException.class);
        verify(organizationService, org.mockito.Mockito.never()).getMembers(ORG_ID, pageable);
    }

    @Test
    @DisplayName("changeRole: 200 OK")
    void changeRole_200() {
        RoleChangeRequest req = new RoleChangeRequest(5L);
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.changeRole(ORG_SLUG, 200L, req).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(roleService).changeRole(ORG_ID, "ORGANIZATION", 200L, req, USER_ID);
    }

    @Test
    @DisplayName("removeMember: 204 No Content")
    void removeMember_204() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.removeMember(ORG_SLUG, 200L).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(roleService).removeMember(ORG_ID, "ORGANIZATION", 200L, USER_ID);
    }

    @Test
    @DisplayName("archiveOrganization: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void archiveOrganization_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.archiveOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        verify(organizationService).archiveOrganization(ORG_ID);
    }

    @Test
    @DisplayName("unarchiveOrganization: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void unarchiveOrganization_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.unarchiveOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        verify(organizationService).unarchiveOrganization(ORG_ID);
    }

    @Test
    @DisplayName("restoreOrganization: 204 No Content（checkSystemAdmin を必ず呼ぶ）")
    void restoreOrganization_204() {
        given(organizationService.resolveOrgIdForRestore(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.restoreOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        // 組織 ADMIN 判定（checkAdminOrAbove）ではなく SYSTEM_ADMIN 判定であることを固定する
        var order = inOrder(accessControlService, organizationService, organizationRestoreService);
        order.verify(accessControlService).checkSystemAdmin(USER_ID);
        order.verify(organizationService).resolveOrgIdForRestore(ORG_SLUG);
        order.verify(organizationRestoreService).restoreOrganization(ORG_ID);
    }

    @Test
    @DisplayName("restoreOrganization: SYSTEM_ADMIN でなければ 403（COMMON_002）を送出する")
    void restoreOrganization_403_whenNotSystemAdmin() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkSystemAdmin(USER_ID);
        assertThatThrownBy(() -> controller.restoreOrganization(ORG_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(organizationService, never()).resolveOrgIdForRestore(any());
        verify(organizationRestoreService, never()).restoreOrganization(any());
    }

    @Test
    @DisplayName("followOrganization: 201 Created（申請/即時承認）")
    void followOrganization_201() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(supporterEntryAccessGate.requireViewerOrEntryEligible("ORGANIZATION", ORG_ID, USER_ID))
                .willReturn(com.mannschaft.app.common.SupporterEntryAccessGate.ApplicantAccess.VIEWER);
        given(supporterService.follow(USER_ID, "ORGANIZATION", ORG_ID))
                .willReturn(ApiResponse.of(FollowStatusResponse.approved()));
        assertThat(controller.followOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        // 認可根治 Wave6: 可視性ゲート・受け入れ可否ゲートを通過してから本体を呼ぶ
        verify(supporterEntryAccessGate).requireViewerOrEntryEligible("ORGANIZATION", ORG_ID, USER_ID);
        verify(organizationService).assertSupporterEnabled(ORG_ID);
        verify(supporterService).follow(USER_ID, "ORGANIZATION", ORG_ID);
    }

    @Test
    @DisplayName("followOrganization: 可視性ラダー未満は例外伝播し、サポーター登録本体を呼ばない")
    void followOrganization_denied_whenNotVisible() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        // CMP-261010-1128: 閲覧できず入口の資格も無い（門が閲覧判定の例外をそのまま投げる）
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(supporterEntryAccessGate)
                .requireViewerOrEntryEligible("ORGANIZATION", ORG_ID, USER_ID);
        assertThatThrownBy(() -> controller.followOrganization(ORG_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(organizationService, never()).assertSupporterEnabled(ORG_ID);
        verify(supporterService, never()).follow(USER_ID, "ORGANIZATION", ORG_ID);
    }

    @Test
    @DisplayName("followOrganization: サポーター受け入れ無効は例外伝播し、サポーター登録本体を呼ばない")
    void followOrganization_denied_whenSupporterDisabled() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(supporterEntryAccessGate.requireViewerOrEntryEligible("ORGANIZATION", ORG_ID, USER_ID))
                .willReturn(com.mannschaft.app.common.SupporterEntryAccessGate.ApplicantAccess.VIEWER);
        willThrow(new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_SUPPORTER_DISABLED))
                .given(organizationService).assertSupporterEnabled(ORG_ID);
        assertThatThrownBy(() -> controller.followOrganization(ORG_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(supporterService, never()).follow(USER_ID, "ORGANIZATION", ORG_ID);
    }

    @Test
    @DisplayName("unfollowOrganization: 204 No Content")
    void unfollowOrganization_204() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.unfollowOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(supporterService).unfollow(USER_ID, "ORGANIZATION", ORG_ID);
    }

    /**
     * OrganizationController#getFollowStatus の自己スコープ契約テスト（認可根治戦役 Wave6 ロットC）。
     *
     * <p>SupporterService#getFollowStatus には常に認証主体の USER_ID のみが渡り、
     * 他ユーザーの ID を指定する経路がエンドポイントに存在しないことを固定する。</p>
     */
    @Test
    @DisplayName("getFollowStatus: 認証主体自身の userId のみで問い合わせる（他ユーザーIDを受け取る経路が無い）")
    void getFollowStatus_自己スコープ() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(supporterService.getFollowStatus(USER_ID, "ORGANIZATION", ORG_ID))
                .willReturn(ApiResponse.of(FollowStatusResponse.approved()));

        assertThat(controller.getFollowStatus(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(supporterService).getFollowStatus(USER_ID, "ORGANIZATION", ORG_ID);
    }

    @Test
    @DisplayName("createInviteToken: 201 Created")
    void createInviteToken_201() {
        CreateInviteTokenRequest req = new CreateInviteTokenRequest(5L, "7d", null);
        InviteTokenIssuedResponse tokenResp = new InviteTokenIssuedResponse("token", new com.mannschaft.app.role.dto.InviteTokenResponse(1L, "ADMIN", null, null, 0, null, LocalDateTime.now()));
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(inviteService.createInviteToken(ORG_ID, "ORGANIZATION", req, USER_ID)).willReturn(ApiResponse.of(tokenResp));
        assertThat(controller.createInviteToken(ORG_SLUG, req).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("getInviteTokens: 200 OK")
    void getInviteTokens_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(inviteService.getInviteTokens(ORG_ID, "ORGANIZATION", USER_ID)).willReturn(List.of());
        assertThat(controller.getInviteTokens(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("revokeInviteToken: 204 No Content")
    void revokeInviteToken_204() {
        assertThat(controller.revokeInviteToken(ORG_SLUG, 99L).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(inviteService).revokeInviteToken(99L, USER_ID);
    }

    @Test
    @DisplayName("getPermissionGroups: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void getPermissionGroups_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(permissionGroupService.getPermissionGroups(ORG_ID, "ORGANIZATION")).willReturn(List.of());
        assertThat(controller.getPermissionGroups(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("getPermissionGroups: ADMIN/DEPUTY でなければ 403（権限設計の閲覧を遮断）")
    void getPermissionGroups_403_whenNotAdmin() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        assertThatThrownBy(() -> controller.getPermissionGroups(ORG_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(permissionGroupService, org.mockito.Mockito.never())
                .getPermissionGroups(ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("getTeams: 200 OK（組織本体と同じ可視性ラダーで判定する）")
    void getTeams_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(orgTeamListService.list(ORG_ID, false, null, false)).willReturn(List.of());
        assertThat(controller.getTeams(ORG_SLUG, null, false).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
    }

    @Test
    @DisplayName("getTeams: 可視性チェックで拒否されたら配下チーム一覧を取得しない")
    void getTeams_visibilityDenied_throws() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.ORGANIZATION, ORG_ID, USER_ID);
        assertThatThrownBy(() -> controller.getTeams(ORG_SLUG, null, false))
                .isInstanceOf(BusinessException.class);
        verify(orgTeamListService, org.mockito.Mockito.never()).list(
                org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.anyBoolean(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("getAllMembers: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void getAllMembers_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(organizationService.getAllMembers(ORG_ID, "INDIVIDUAL")).willReturn(List.of());
        assertThat(controller.getAllMembers(ORG_SLUG, "INDIVIDUAL", 50).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
    }

    @Test
    @DisplayName("getAllMembers: ADMIN/DEPUTY でなければ 403 を送出し名簿取得本体を呼ばない")
    void getAllMembers_403_whenNotAdmin() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION");
        assertThatThrownBy(() -> controller.getAllMembers(ORG_SLUG, "INDIVIDUAL", 50))
                .isInstanceOf(BusinessException.class);
        verify(organizationService, org.mockito.Mockito.never()).getAllMembers(ORG_ID, "INDIVIDUAL");
    }

    @Test
    @DisplayName("createPermissionGroup: 201 Created")
    void createPermissionGroup_201() {
        PermissionGroupRequest req = new PermissionGroupRequest("グループ", "ADMIN", List.of(1L));
        PermissionGroupResponse resp = new PermissionGroupResponse(1L, "グループ", null, List.of(), LocalDateTime.now());
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(permissionGroupService.createPermissionGroup(ORG_ID, "ORGANIZATION", req, USER_ID)).willReturn(ApiResponse.of(resp));
        assertThat(controller.createPermissionGroup(ORG_SLUG, req).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("updatePermissionGroup: 200 OK")
    void updatePermissionGroup_200() {
        PermissionGroupRequest req = new PermissionGroupRequest("更新", "ADMIN", List.of(1L));
        PermissionGroupResponse resp = new PermissionGroupResponse(50L, "更新", null, List.of(), LocalDateTime.now());
        given(permissionGroupService.updatePermissionGroup(50L, req, USER_ID)).willReturn(ApiResponse.of(resp));
        assertThat(controller.updatePermissionGroup(ORG_SLUG, 50L, req).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("deletePermissionGroup: 204 No Content")
    void deletePermissionGroup_204() {
        assertThat(controller.deletePermissionGroup(ORG_SLUG, 50L).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(permissionGroupService).deletePermissionGroup(50L, USER_ID);
    }

    @Test
    @DisplayName("assignUserPermissionGroups: 200 OK")
    void assignUserPermissionGroups_200() {
        UserPermissionGroupAssignRequest req = new UserPermissionGroupAssignRequest(List.of(1L, 2L));
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.assignUserPermissionGroups(ORG_SLUG, 200L, req).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(permissionGroupService).assignUserPermissionGroups(200L, ORG_ID, "ORGANIZATION", req, USER_ID);
    }

    @Test
    @DisplayName("getBlocks: 200 OK")
    void getBlocks_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(blockService.getBlocks(ORG_ID, "ORGANIZATION", USER_ID)).willReturn(List.of());
        assertThat(controller.getBlocks(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("blockUser: 201 Created")
    void blockUser_201() {
        BlockRequest req = new BlockRequest(300L, "スパム");
        BlockResponse resp = new BlockResponse(1L, 300L, "テスト", "ブロッカー", "スパム", LocalDateTime.now());
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(blockService.blockUser(ORG_ID, "ORGANIZATION", req, USER_ID)).willReturn(ApiResponse.of(resp));
        assertThat(controller.blockUser(ORG_SLUG, req).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("unblockUser: 204 No Content")
    void unblockUser_204() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.unblockUser(ORG_SLUG, 300L).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(blockService).unblockUser(eq(ORG_ID), eq("ORGANIZATION"), eq(300L), any());
    }

    @Test
    @DisplayName("getMyPermissions: 200 OK")
    void getMyPermissions_200() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(roleService.resolveEffectivePermissions(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(List.of("PERM_001"));
        given(accessControlService.getRoleName(USER_ID, ORG_ID, "ORGANIZATION")).willReturn("ADMIN");
        ResponseEntity<ApiResponse<EffectivePermissionsResponse>> resp = controller.getMyPermissions(ORG_SLUG);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody().getData().getRoleName()).isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("getMyPermissions: SYSTEM_ADMIN と対象組織 ADMIN の兼任者は roleName が SYSTEM_ADMIN でも scopeAdmin=true")
    void getMyPermissions_systemAdminAlsoOrgAdmin_scopeAdminTrue() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(roleService.resolveEffectivePermissions(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(List.of());
        given(accessControlService.getRoleName(USER_ID, ORG_ID, "ORGANIZATION")).willReturn("SYSTEM_ADMIN");
        given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        EffectivePermissionsResponse body = controller.getMyPermissions(ORG_SLUG).getBody().getData();
        assertThat(body.getRoleName()).isEqualTo("SYSTEM_ADMIN");
        assertThat(body.isScopeAdmin()).isTrue();
    }

    @Test
    @DisplayName("getMyPermissions: SYSTEM_ADMIN のみ（対象組織の ADMIN 割当なし）は scopeAdmin=false")
    void getMyPermissions_systemAdminOnly_scopeAdminFalse() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(roleService.resolveEffectivePermissions(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(List.of());
        given(accessControlService.getRoleName(USER_ID, ORG_ID, "ORGANIZATION")).willReturn("SYSTEM_ADMIN");
        given(accessControlService.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);
        assertThat(controller.getMyPermissions(ORG_SLUG).getBody().getData().isScopeAdmin()).isFalse();
    }

    @Test
    @DisplayName("getMyPermissions: scopeAdminOrDeputy は AccessControlService#isAdminOrAbove の結果を JSON で返す（CMP-261124-0159 PR-R）")
    void getMyPermissions_scopeAdminOrDeputy_serialized() throws Exception {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        given(roleService.resolveEffectivePermissions(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(List.of());
        given(accessControlService.getRoleName(USER_ID, ORG_ID, "ORGANIZATION")).willReturn("SYSTEM_ADMIN");
        given(accessControlService.isAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true, false);
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        com.fasterxml.jackson.databind.JsonNode first =
                mapper.valueToTree(controller.getMyPermissions(ORG_SLUG).getBody().getData());
        com.fasterxml.jackson.databind.JsonNode second =
                mapper.valueToTree(controller.getMyPermissions(ORG_SLUG).getBody().getData());

        assertThat(first.path("scopeAdminOrDeputy").isBoolean()).as("scopeAdminOrDeputy が JSON に出る").isTrue();
        assertThat(first.path("scopeAdminOrDeputy").asBoolean()).isTrue();
        assertThat(second.path("scopeAdminOrDeputy").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("leaveOrganization: 204 No Content")
    void leaveOrganization_204() {
        given(organizationService.resolveOrgId(ORG_SLUG)).willReturn(ORG_ID);
        assertThat(controller.leaveOrganization(ORG_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(roleService).leaveScope(USER_ID, ORG_ID, "ORGANIZATION");
    }
}
