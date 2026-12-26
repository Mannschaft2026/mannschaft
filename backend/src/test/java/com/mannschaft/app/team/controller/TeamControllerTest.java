package com.mannschaft.app.team.controller;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.role.service.InviteService;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamRestoreService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;

/**
 * {@link TeamController} の単体テスト。
 *
 * <p>主眼: チーム取得・メンバー一覧の <strong>可視性認可（F00 委譲）</strong>を検証する。
 * 非メンバー（可視性ラダー未満）は {@link ContentVisibilityChecker#assertCanView} が
 * 例外を投げ、Service 本体（取得処理）が呼ばれずに 403/404 へ伝播することを確認する。
 * これは「visibility=MEMBERS_AND_ABOVE のチームに非メンバーが 200 アクセスしてメンバー情報が
 * 漏洩する」実機 E2E バグの回帰テストである。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TeamController 単体テスト")
class TeamControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final String TEAM_SLUG = "test-team";

    @Mock private TeamService teamService;
    @Mock private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Mock private TeamRestoreService teamRestoreService;
    @Mock private com.mannschaft.app.team.service.TeamOrgSummaryService teamOrgSummaryService;
    @Mock private RoleService roleService;
    @Mock private AccessControlService accessControlService;
    @Mock private InviteService inviteService;
    @Mock private PermissionGroupService permissionGroupService;
    @Mock private BlockService blockService;
    @Mock private SupporterService supporterService;
    @Mock private FollowService followService;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    /** CMP-261010-1128: follow の事前検査（閲覧者か・入口の資格者か）はこの門が決める。 */
    @Mock private com.mannschaft.app.common.SupporterEntryAccessGate supporterEntryAccessGate;
    @Mock private TeamVisibilityTransitionFacade teamVisibilityTransitionFacade;
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;
    // 閉鎖の適用部品。ゲートは開放（既定の isClosed=false）なので応答はそのまま通る。
    @org.mockito.Spy private com.mannschaft.app.team.service.TeamClosurePolicy teamClosurePolicy =
            new com.mannschaft.app.team.service.TeamClosurePolicy(
                    org.mockito.Mockito.mock(ExtendedScopeGate.class));

    @InjectMocks
    private TeamController controller;

    @BeforeEach
    void setUpSecurityContext() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(USER_ID), null, List.of()));
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private TeamResponse teamResponse() {
        return TeamResponse.builder()
                .id(TEAM_SLUG)
                .slug(TEAM_SLUG)
                .basicInfo(new TeamResponse.TeamBasicInfoDto("テストチーム", null, null, null))
                .visibility(new TeamResponse.TeamVisibilityDto("MEMBERS_AND_ABOVE", true))
                .timestamps(new TeamResponse.TeamTimestampsDto(null, LocalDateTime.now()))
                .build();
    }

    // ========================================
    // getTeam: 可視性認可
    // ========================================

    @Test
    @DisplayName("getTeam: 可視性チェック通過時は 200 OK（PUBLIC 等の許可ケース）")
    void getTeam_200_whenVisibilityAllows() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(teamService.getTeam(TEAM_SLUG)).willReturn(ApiResponse.of(teamResponse()));
        assertThat(controller.getTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        // F00 正準: TEAM 可視性を ContentVisibilityChecker に委譲して判定している
        verify(contentVisibilityChecker).assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("getTeam: 非メンバー（可視性ラダー未満）は例外伝播し、Service 取得本体を呼ばない")
    void getTeam_denied_whenNonMember() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.getTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).getTeam(TEAM_SLUG);
    }

    // ========================================
    // getMembers: 可視性認可（メンバー情報列挙の遮断）
    // ========================================

    @Test
    @DisplayName("getMembers: 可視性チェック通過時は 200 OK")
    void getMembers_200_whenVisibilityAllows() {
        Pageable pageable = PageRequest.of(0, 10);
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(teamService.getMembers(TEAM_ID, pageable)).willReturn(
                PagedResponse.of(
                        List.of(new MemberResponse(USER_ID, "テスト", null, "ADMIN", LocalDateTime.now())),
                        new PagedResponse.PageMeta(1L, 0, 10, 1)));
        assertThat(controller.getMembers(TEAM_SLUG, pageable).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("getMembers: 非メンバーはメンバー一覧を取得できない（userId/displayName/role 漏洩の遮断）")
    void getMembers_denied_whenNonMember() {
        Pageable pageable = PageRequest.of(0, 10);
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.getMembers(TEAM_SLUG, pageable))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).getMembers(TEAM_ID, pageable);
    }

    // ========================================
    // getAllMembers: 一括取得（CMP-260912-1525）— 認可はページング経路と同一
    // ========================================

    @Test
    @DisplayName("getAllMembers: 可視性チェック通過時は 200 OK で全員が 1 レスポンスで返る")
    void getAllMembers_200_whenVisibilityAllows() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(teamService.getAllMembers(TEAM_ID)).willReturn(
                List.of(new MemberResponse(USER_ID, "テスト", null, "ADMIN", LocalDateTime.now()),
                        new MemberResponse(2L, "テスト2", null, "MEMBER", LocalDateTime.now())));

        var response = controller.getAllTeamMembers(TEAM_SLUG);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData()).hasSize(2);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("getAllMembers: 非メンバーは一括取得でもメンバー一覧を取得できない（列挙の遮断）")
    void getAllMembers_denied_whenNonMember() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);

        assertThatThrownBy(() -> controller.getAllTeamMembers(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).getAllMembers(TEAM_ID);
    }

    // ========================================
    // 管理者向け permission_groups（F01.2 02_api_design.md §メンバー一覧・F01.2.1 8-D）
    // ========================================

    private static MemberResponse.PermissionGroupRef ref(long id, String name) {
        return new MemberResponse.PermissionGroupRef(id, name);
    }

    private void stubTeamMembers() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
    }

    @Test
    @DisplayName("getMembers: 管理者（DEPUTY_ADMIN 以上）には DEPUTY/MEMBER の割当済み権限グループを一括取得して載せる")
    void getMembers_attachesPermissionGroups_forAdminViewer() {
        Pageable pageable = PageRequest.of(0, 10);
        stubTeamMembers();
        given(teamService.getMembers(TEAM_ID, pageable)).willReturn(PagedResponse.of(
                List.of(new MemberResponse(1L, "管理者", null, "ADMIN", LocalDateTime.now()),
                        new MemberResponse(2L, "担当", null, "MEMBER", LocalDateTime.now()),
                        new MemberResponse(3L, "未割当", null, "MEMBER", LocalDateTime.now())),
                new PagedResponse.PageMeta(3L, 0, 10, 1)));
        given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(permissionGroupService.findAssignedGroupsByUser(TEAM_ID, "TEAM", List.of(1L, 2L, 3L)))
                .willReturn(java.util.Map.of(1L, List.of(ref(9, "ignored-for-admin-role")),
                        2L, List.of(ref(5, "加盟担当"))));

        var body = controller.getMembers(TEAM_SLUG, pageable).getBody();

        assertThat(body).isNotNull();
        var data = body.getData();
        // ADMIN ロールは対象外（空配列）。割当のある MEMBER は載り、未割当 MEMBER は空配列
        assertThat(data.get(0).getPermissionGroups()).isEmpty();
        assertThat(data.get(1).getPermissionGroups()).extracting(MemberResponse.PermissionGroupRef::id).containsExactly(5L);
        assertThat(data.get(2).getPermissionGroups()).isEmpty();
        verify(permissionGroupService).findAssignedGroupsByUser(TEAM_ID, "TEAM", List.of(1L, 2L, 3L));
    }

    @Test
    @DisplayName("getMembers: 一般メンバー・非メンバーには permission_groups を載せず、権限グループの検索もしない")
    void getMembers_omitsPermissionGroups_forNonAdminViewer() {
        Pageable pageable = PageRequest.of(0, 10);
        stubTeamMembers();
        given(teamService.getMembers(TEAM_ID, pageable)).willReturn(PagedResponse.of(
                List.of(new MemberResponse(2L, "担当", null, "MEMBER", LocalDateTime.now())),
                new PagedResponse.PageMeta(1L, 0, 10, 1)));

        var body = controller.getMembers(TEAM_SLUG, pageable).getBody();

        assertThat(body).isNotNull();
        assertThat(body.getData().get(0).getPermissionGroups()).isNull();
        verify(permissionGroupService, Mockito.never()).findAssignedGroupsByUser(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    @DisplayName("getAllMembers: 管理者には同様に permission_groups を載せ、一般メンバーには載せない")
    void getAllMembers_attachesPermissionGroups_onlyForAdminViewer() {
        stubTeamMembers();
        given(teamService.getAllMembers(TEAM_ID)).willReturn(
                List.of(new MemberResponse(2L, "担当", null, "DEPUTY_ADMIN", LocalDateTime.now())));
        given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(permissionGroupService.findAssignedGroupsByUser(TEAM_ID, "TEAM", List.of(2L)))
                .willReturn(java.util.Map.of(2L, List.of(ref(5, "加盟担当"))));

        var admin = controller.getAllTeamMembers(TEAM_SLUG).getBody();
        assertThat(admin).isNotNull();
        assertThat(admin.getData().get(0).getPermissionGroups()).hasSize(1);

        given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        var member = controller.getAllTeamMembers(TEAM_SLUG).getBody();
        assertThat(member).isNotNull();
        assertThat(member.getData().get(0).getPermissionGroups()).isNull();
    }

    @Test
    @DisplayName("getMembers: 対象チームの ADMIN/DEPUTY 割当が無い SYSTEM_ADMIN 単独には載せない（権限グループ一覧と同じスコープ管理者判定）")
    void getMembers_omitsPermissionGroups_forSystemAdminWithoutTeamRole() {
        Pageable pageable = PageRequest.of(0, 10);
        stubTeamMembers();
        given(teamService.getMembers(TEAM_ID, pageable)).willReturn(PagedResponse.of(
                List.of(new MemberResponse(2L, "担当", null, "MEMBER", LocalDateTime.now())),
                new PagedResponse.PageMeta(1L, 0, 10, 1)));
        // hasRoleOrAbove は SYSTEM_ADMIN を最強ロールとして解決するため、所属の無い SYSTEM_ADMIN でも真になる
        org.mockito.Mockito.lenient().when(accessControlService.hasRoleOrAbove(USER_ID, TEAM_ID, "TEAM", "DEPUTY_ADMIN"))
                .thenReturn(true);
        given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        var body = controller.getMembers(TEAM_SLUG, pageable).getBody();

        assertThat(body).isNotNull();
        assertThat(body.getData().get(0).getPermissionGroups()).isNull();
        verify(permissionGroupService, Mockito.never()).findAssignedGroupsByUser(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyCollection());
    }

    @Test
    @DisplayName("MemberResponse: permissionGroups が null のときは JSON に出さない（一般メンバー向けの応答を変えない）")
    void memberResponse_omitsNullPermissionGroupsInJson() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
        var plain = mapper.writeValueAsString(new MemberResponse(1L, "a", null, "MEMBER", LocalDateTime.now()));
        assertThat(plain).doesNotContain("permissionGroups");
        var withGroups = mapper.writeValueAsString(
                new MemberResponse(1L, "a", null, "MEMBER", LocalDateTime.now()).withPermissionGroups(List.of(ref(5, "x"))));
        assertThat(withGroups).contains("\"permissionGroups\":[{\"id\":5,\"name\":\"x\"}]");
    }

    @Test
    @DisplayName("getTeam: 不在チームは NOT_FOUND がそのまま伝播（IDOR/エニュメレーション対策）")
    void getTeam_notFound_propagates() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_004))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.getTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).getTeam(TEAM_SLUG);
    }

    // ========================================
    // 認可根治戦役 Wave6: 更新・削除・アーカイブ・権限グループ・譲渡・復元
    // ========================================

    /** ADMIN/DEPUTY ガードが 403（COMMON_002）で拒否する状態を作る。 */
    private void denyAdminOrAbove() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("updateTeam: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void updateTeam_200() {
        UpdateTeamRequest req = new UpdateTeamRequest();
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(teamVisibilityTransitionFacade.updateTeam(TEAM_ID, req, USER_ID)).willReturn(ApiResponse.of(teamResponse()));
        assertThat(controller.updateTeam(TEAM_SLUG, req).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("updateTeam: ADMIN/DEPUTY でなければ 403 を送出し更新本体を呼ばない")
    void updateTeam_403_whenNotAdmin() {
        UpdateTeamRequest req = new UpdateTeamRequest();
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        denyAdminOrAbove();
        assertThatThrownBy(() -> controller.updateTeam(TEAM_SLUG, req))
                .isInstanceOf(BusinessException.class);
        verify(teamVisibilityTransitionFacade, Mockito.never()).updateTeam(TEAM_ID, req, USER_ID);
    }

    @Test
    @DisplayName("CMP-261124-0159 AC-0159-51: 事前問い合わせは PATCH と同じ checkAdminOrAbove を通し、拒否なら本体を呼ばない")
    void getVisibilityChangePreview_403_whenNotAdmin() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        denyAdminOrAbove();
        assertThatThrownBy(() -> controller.getVisibilityChangePreview(TEAM_SLUG, "MEMBERS_AND_ABOVE"))
                .isInstanceOf(BusinessException.class);
        verify(teamVisibilityTransitionFacade, Mockito.never()).preview(TEAM_ID, "MEMBERS_AND_ABOVE");
    }

    @Test
    @DisplayName("deleteTeam: 204 No Content（checkAdminOrAbove を必ず呼ぶ）")
    void deleteTeam_204() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        assertThat(controller.deleteTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
        verify(teamService).deleteTeam(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("deleteTeam: ADMIN/DEPUTY でなければ 403 を送出し削除本体を呼ばない")
    void deleteTeam_403_whenNotAdmin() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        denyAdminOrAbove();
        assertThatThrownBy(() -> controller.deleteTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).deleteTeam(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("archiveTeam: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void archiveTeam_200() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        assertThat(controller.archiveTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
        verify(teamService).archiveTeam(TEAM_ID);
    }

    @Test
    @DisplayName("archiveTeam: ADMIN/DEPUTY でなければ 403 を送出しアーカイブ本体を呼ばない")
    void archiveTeam_403_whenNotAdmin() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        denyAdminOrAbove();
        assertThatThrownBy(() -> controller.archiveTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).archiveTeam(TEAM_ID);
    }

    @Test
    @DisplayName("unarchiveTeam: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void unarchiveTeam_200() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        assertThat(controller.unarchiveTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
        verify(teamService).unarchiveTeam(TEAM_ID);
    }

    @Test
    @DisplayName("unarchiveTeam: ADMIN/DEPUTY でなければ 403 を送出しアーカイブ解除本体を呼ばない")
    void unarchiveTeam_403_whenNotAdmin() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        denyAdminOrAbove();
        assertThatThrownBy(() -> controller.unarchiveTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).unarchiveTeam(TEAM_ID);
    }

    @Test
    @DisplayName("restoreTeam: 204 No Content（checkSystemAdmin を必ず呼ぶ）")
    void restoreTeam_204() {
        given(teamService.resolveTeamIdForRestore(TEAM_SLUG)).willReturn(TEAM_ID);
        assertThat(controller.restoreTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        // チーム ADMIN 判定（checkAdminOrAbove）ではなく SYSTEM_ADMIN 判定であることを固定する
        verify(accessControlService).checkSystemAdmin(USER_ID);
        verify(teamRestoreService).restoreTeam(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("restoreTeam: SYSTEM_ADMIN でなければ 403 を送出し復元本体を呼ばない")
    void restoreTeam_403_whenNotSystemAdmin() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkSystemAdmin(USER_ID);
        assertThatThrownBy(() -> controller.restoreTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).resolveTeamIdForRestore(Mockito.anyString());
        verify(teamRestoreService, Mockito.never()).restoreTeam(Mockito.anyLong(), Mockito.anyLong());
    }

    @Test
    @DisplayName("getPermissionGroups: 200 OK（checkAdminOrAbove を必ず呼ぶ）")
    void getPermissionGroups_200() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(permissionGroupService.getPermissionGroups(TEAM_ID, "TEAM")).willReturn(List.of());
        given(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        assertThat(controller.getPermissionGroups(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        // CMP-261124-0159: ADMIN / DEPUTY の判定に親チーム上限を AND した PR-SA の門（isScopeAdminOrAbove）を通す
        verify(scopeContentAccessGate).isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("getPermissionGroups: ADMIN/DEPUTY でなければ 403（権限設計の閲覧を遮断）")
    void getPermissionGroups_403_whenNotAdmin() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> controller.getPermissionGroups(TEAM_SLUG))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        verify(permissionGroupService, Mockito.never()).getPermissionGroups(TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("getOrganizations: 200 OK（チーム本体と同じ可視性ラダーで判定する）")
    void getOrganizations_200() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(teamOrgSummaryService.list(TEAM_ID, false)).willReturn(List.of());
        assertThat(controller.getOrganizations(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("getOrganizations: 可視性チェックで拒否されたら所属組織一覧を取得しない")
    void getOrganizations_denied_whenNonMember() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.getOrganizations(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamOrgSummaryService, Mockito.never()).list(Mockito.eq(TEAM_ID), Mockito.anyBoolean());
    }

    @Test
    @DisplayName("getTeamFollowers: 200 OK（メンバー一覧と同じ可視性ラダーで判定する）")
    void getTeamFollowers_200() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(followService.getTeamFollowers(TEAM_ID, 20, false)).willReturn(List.of());
        assertThat(controller.getTeamFollowers(TEAM_SLUG, 20).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(contentVisibilityChecker).assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("getTeamFollowers: 可視性チェックで拒否されたらフォロワー一覧を取得しない")
    void getTeamFollowers_denied_whenNonMember() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(contentVisibilityChecker)
                .assertCanView(ReferenceType.TEAM, TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.getTeamFollowers(TEAM_SLUG, 20))
                .isInstanceOf(BusinessException.class);
        verify(followService, Mockito.never()).getTeamFollowers(TEAM_ID, 20, false);
    }

    // ========================================
    // followTeam: サポーター自己登録の可視性・受け入れ可否ゲート（認可根治 Wave6）
    // ========================================

    @Test
    @DisplayName("followTeam: 可視性・受け入れ可否ともに通過すれば 201 Created（正常系）")
    void followTeam_201_whenGatesPass() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(supporterEntryAccessGate.requireViewerOrEntryEligible("TEAM", TEAM_ID, USER_ID))
                .willReturn(com.mannschaft.app.common.SupporterEntryAccessGate.ApplicantAccess.VIEWER);
        given(supporterService.follow(USER_ID, "TEAM", TEAM_ID))
                .willReturn(ApiResponse.of(FollowStatusResponse.approved()));
        assertThat(controller.followTeam(TEAM_SLUG).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        verify(supporterEntryAccessGate).requireViewerOrEntryEligible("TEAM", TEAM_ID, USER_ID);
        verify(teamService).assertSupporterEnabled(TEAM_ID);
        verify(supporterService).follow(USER_ID, "TEAM", TEAM_ID);
    }

    @Test
    @DisplayName("followTeam: 可視性ラダー未満は例外伝播し、サポーター登録本体を呼ばない")
    void followTeam_denied_whenNotVisible() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        // CMP-261010-1128: 閲覧できず入口の資格も無い（門が閲覧判定の例外をそのまま投げる）
        willThrow(new BusinessException(VisibilityErrorCode.VISIBILITY_001))
                .given(supporterEntryAccessGate)
                .requireViewerOrEntryEligible("TEAM", TEAM_ID, USER_ID);
        assertThatThrownBy(() -> controller.followTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(teamService, Mockito.never()).assertSupporterEnabled(TEAM_ID);
        verify(supporterService, Mockito.never()).follow(USER_ID, "TEAM", TEAM_ID);
    }

    @Test
    @DisplayName("followTeam: サポーター受け入れ無効は例外伝播し、サポーター登録本体を呼ばない")
    void followTeam_denied_whenSupporterDisabled() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(supporterEntryAccessGate.requireViewerOrEntryEligible("TEAM", TEAM_ID, USER_ID))
                .willReturn(com.mannschaft.app.common.SupporterEntryAccessGate.ApplicantAccess.VIEWER);
        willThrow(new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_SUPPORTER_DISABLED))
                .given(teamService).assertSupporterEnabled(TEAM_ID);
        assertThatThrownBy(() -> controller.followTeam(TEAM_SLUG))
                .isInstanceOf(BusinessException.class);
        verify(supporterService, Mockito.never()).follow(USER_ID, "TEAM", TEAM_ID);
    }

    // ════════════════════════════════════════════════════════════
    // 自己スコープ契約テスト: createTeam / getFollowStatus / unfollowTeam
    // ════════════════════════════════════════════════════════════

    /** TeamController#createTeam の自己スコープ性を固定する契約テスト。 */
    @Test
    @DisplayName("createTeam は SecurityUtils.getCurrentUserId() のみを作成者として渡す")
    void createTeam_boundToCurrentUserOnly() {
        com.mannschaft.app.team.dto.CreateTeamRequest request =
                new com.mannschaft.app.team.dto.CreateTeamRequest();
        request.setName("テストチーム");
        given(teamService.createTeam(USER_ID, request)).willReturn(ApiResponse.of(teamResponse()));

        controller.createTeam(request);

        // 他人の userId を作成者として渡す経路が存在しないことの裏取り。
        verify(teamService).createTeam(USER_ID, request);
    }

    /** TeamController#getFollowStatus の自己スコープ性を固定する契約テスト。 */
    @Test
    @DisplayName("getFollowStatus は SecurityUtils.getCurrentUserId() のみを検索条件に渡す")
    void getFollowStatus_boundToCurrentUserOnly() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);
        given(supporterService.getFollowStatus(USER_ID, "TEAM", TEAM_ID))
                .willReturn(ApiResponse.of(new FollowStatusResponse("NONE")));

        controller.getFollowStatus(TEAM_SLUG);

        // 他人の userId を検索条件に渡す経路が存在しないことの裏取り。
        verify(supporterService).getFollowStatus(USER_ID, "TEAM", TEAM_ID);
    }

    /** TeamController#unfollowTeam の自己スコープ性を固定する契約テスト。 */
    @Test
    @DisplayName("unfollowTeam は SecurityUtils.getCurrentUserId() 自身のフォロー関係のみを解除する")
    void unfollowTeam_boundToCurrentUserOnly() {
        given(teamService.resolveTeamId(TEAM_SLUG)).willReturn(TEAM_ID);

        controller.unfollowTeam(TEAM_SLUG);

        // 他人の userId のフォロー関係を解除する経路が存在しないことの裏取り。
        verify(supporterService).unfollow(USER_ID, "TEAM", TEAM_ID);
    }
}
