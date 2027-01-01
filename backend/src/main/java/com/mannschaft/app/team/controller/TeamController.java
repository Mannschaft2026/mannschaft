package com.mannschaft.app.team.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.team.service.TeamOrgSummaryService;
import com.mannschaft.app.team.service.TeamRestoreService;
import com.mannschaft.app.team.service.TeamClosurePolicy;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.ratelimit.RateLimitExceededResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.service.FollowService;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.role.service.InviteService;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.role.dto.BlockRequest;
import com.mannschaft.app.role.dto.BlockResponse;
import com.mannschaft.app.role.dto.CreateInviteTokenRequest;
import com.mannschaft.app.role.dto.EffectivePermissionsResponse;
import com.mannschaft.app.role.dto.InviteTokenIssuedResponse;
import com.mannschaft.app.role.dto.InviteTokenResponse;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import com.mannschaft.app.common.dto.SlugAvailabilityResponse;
import com.mannschaft.app.team.dto.CreateTeamRequest;
import com.mannschaft.app.team.dto.RenameSlugRequest;
import com.mannschaft.app.team.dto.TeamOrgSummaryResponse;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.TeamSummaryResponse;
import com.mannschaft.app.team.dto.TeamVisibilityChangePreviewResponse;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.supporter.dto.BulkApproveRequest;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.dto.SupporterApplicationResponse;
import com.mannschaft.app.supporter.dto.SupporterResponse;
import com.mannschaft.app.supporter.dto.SupporterSettingsResponse;
import com.mannschaft.app.supporter.dto.UpdateSupporterSettingsRequest;
import com.mannschaft.app.supporter.service.SupporterApplicationListFacade;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.supporter.service.ApplicantProjection;
import com.mannschaft.app.supporter.dto.SupporterEntryResponse;
import com.mannschaft.app.common.SupporterEntryAccessGate;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チーム管理コントローラー。
 * チームのCRUD・アーカイブ・メンバー管理・招待・権限グループ・ブロックのエンドポイントを提供する。
 */
@RestController
@RequestMapping("/api/v1/teams")
@Tag(name = "チーム管理")
@RequiredArgsConstructor
public class TeamController {

    private static final String SCOPE_TYPE = "TEAM";

    private final TeamService teamService;
    private final TeamRestoreService teamRestoreService;
    private final RoleService roleService;
    private final AccessControlService accessControlService;
    private final TeamOrgSummaryService teamOrgSummaryService;
    private final InviteService inviteService;
    private final PermissionGroupService permissionGroupService;
    private final BlockService blockService;
    private final SupporterService supporterService;
    /** サポーター申請の入口の門（CMP-261010-1128。slug から入口資格までを固定の問い合わせで判定する）。 */
    private final SupporterEntryAccessGate supporterEntryAccessGate;
    private final SupporterApplicationListFacade supporterApplicationListFacade;
    /** 運営アカウントの所属禁止の判定を取引の外で済ませる（team / supporter の取引を role へ越境させない。D-3T）。 */
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    private final FollowService followService;
    private final TeamClosurePolicy teamClosurePolicy;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final TeamVisibilityTransitionFacade teamVisibilityTransitionFacade;
    private final ScopeContentAccessGate scopeContentAccessGate;
    /** 予約管理の門（CMP-261225-0240。me/permissions の canManageReservations を門と同じ値にする）。 */
    private final ReservationManageAccessGate reservationManageAccessGate;
    /** 募集管理の門（CMP-261217-1436。me/permissions の canManageRecruitments を門と同じ値にする）。 */
    private final RecruitmentManageAccessGate recruitmentManageAccessGate;


    // ========================================
    // チーム CRUD
    // ========================================

    @SelfScopedEndpoint("TeamService#createTeam は SecurityUtils.getCurrentUserId() を"
            + "作成者として新規チームを作るのみで、他人の識別子を指定する余地が無い")
    @PostMapping
    @Operation(summary = "チーム作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "柱③-A: 同名候補が存在し確認が必要（confirmDuplicate 未指定、または"
                    + " fingerprint 不一致＝確認後に新たな同名が出現）。候補一覧・fingerprint を返す",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            implementation = com.mannschaft.app.common.duplicatename
                                    .DuplicateNameConfirmationErrorResponse.class)))
    public ResponseEntity<ApiResponse<TeamResponse>> createTeam(
            @Valid @RequestBody CreateTeamRequest req) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(teamClosurePolicy.applySupporterCount(PlatformAccountAffiliationPolicy.callJudged(
                        platformAccountAffiliationPolicy.judge(List.of(userId)),
                        () -> teamService.createTeam(userId, req))));
    }

    /**
     * チームをキーワード検索する。
     *
     * <p>結果は <b>PUBLIC かつ未アーカイブ</b>のチームのみに限定される（可視性フィルタは
     * {@code TeamRepository#searchByKeyword} のクエリが担保。論理削除は {@code @SQLRestriction} が除外）。</p>
     */
    // 全ユーザーに同一内容を返す（PUBLIC チームのみ）参照系 EP。/api/v1/teams/search は
    // permitAll 未登録のため SecurityConfig の anyRequest().authenticated() で
    // 認証必須が強制される（同名の /api/v1/public/teams/search とは別エンドポイント）。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/search")
    @Operation(summary = "チーム検索（PUBLIC かつ未アーカイブのチームのみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<TeamSummaryResponse>> searchTeams(
            @RequestParam(required = false) String keyword, Pageable pageable) {
        return ResponseEntity.ok(teamClosurePolicy.applySupporterCount(teamService.searchTeams(keyword, pageable)));
    }

    // 全ユーザーに同一内容を返す（重複有無のみ）参照系 EP。/api/v1/teams/slug-available は
    // permitAll 未登録のため SecurityConfig の anyRequest().authenticated() で
    // 認証必須が強制される。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/slug-available")
    @Operation(summary = "slug 可用性チェック（作成前のリアルタイム検証・村方式統一）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "判定結果")
    public ResponseEntity<ApiResponse<SlugAvailabilityResponse>> checkSlugAvailability(
            @RequestParam String slug) {
        return ResponseEntity.ok(ApiResponse.of(teamService.checkSlugAvailability(slug)));
    }

    @GetMapping("/{slug}")
    @Operation(summary = "チーム取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<TeamResponse>> getTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: チームの visibility ラダーを ContentVisibilityChecker に委譲して判定する。
        // PUBLIC は未認証含め公開、それ以外は閲覧可能ロール未満（非メンバー等）に 403、不在は 404。
        contentVisibilityChecker.assertCanView(
                ReferenceType.TEAM, id, SecurityUtils.getCurrentUserIdOrNull());
        return ResponseEntity.ok(teamClosurePolicy.applySupporterCount(teamService.getTeam(slug)));
    }

    @PatchMapping("/{slug}")
    @Operation(summary = "チーム更新（ADMIN/DEPUTY のみ）",
            description = "公開範囲を公開側からメンバー限定（MEMBERS_AND_ABOVE）へ変えるときは confirmSupporterRemoval=true が必須。"
                    + "サポーター・ゲストを外し、PENDING のサポーター申請を却下し、SUPPORTER 招待トークン・共有リンク・"
                    + "サイネージのトークンを無効化する（CMP-261124-0159）。応答の visibilityTransition に実数を返す。"
                    + "公開範囲か supporterEnabled を指定した要求は version を照合する（CMP-261010-1127。名前だけの要求は照合しない）。"
                    + "応答の metadata.version は更新後の版")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "メンバー限定への変更で confirmSupporterRemoval が true でない（TEAM_074）、"
                    + "または公開範囲・supporterEnabled を指定した要求の version が古い（COMMON_003）。いずれも何も変更しない")
    public ResponseEntity<ApiResponse<TeamResponse>> updateTeam(
            @PathVariable String slug, @Valid @RequestBody UpdateTeamRequest req) {
        Long id = teamService.resolveTeamId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // F00 正準: チームそのものの設定変更は当該チームの ADMIN/DEPUTY 相当のみ許可する
        //（同一クラスの兄弟 EP renameSlug と同じ流儀に揃える）。
        accessControlService.checkAdminOrAbove(userId, id, SCOPE_TYPE);
        return ResponseEntity.ok(teamClosurePolicy.applySupporterCount(
                teamVisibilityTransitionFacade.updateTeam(id, req, userId)));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "チームの公開範囲の変更（PATCH /teams/{slug}）の事前確認であり、チーム管理の中核操作として機能フラグで閉じない")
    @GetMapping("/{slug}/visibility-change-preview")
    @Operation(summary = "公開範囲変更の事前問い合わせ（ADMIN/DEPUTY のみ・副作用なし）",
            description = "公開範囲を変えた場合に外れるサポーター・ゲストの人数、却下される申請数、無効化される"
                    + " SUPPORTER 招待トークン数と、PATCH に使う version を返す（CMP-261124-0159）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "visibility が不正（COMMON_001）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない（PATCH の拒否と同一）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない（TEAM_001）")
    public ResponseEntity<ApiResponse<TeamVisibilityChangePreviewResponse>> getVisibilityChangePreview(
            @PathVariable String slug, @RequestParam String visibility) {
        Long id = teamService.resolveTeamId(slug);
        // 認可は PATCH /{slug} と同一（権限なしは PATCH の拒否と同一応答。公開範囲の値の検証より前に行う）
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(ApiResponse.of(teamVisibilityTransitionFacade.preview(id, visibility)));
    }

    @PutMapping("/{slug}/slug")
    @Operation(summary = "チーム slug リネーム（ADMIN/DEPUTY のみ・旧slugは301解決用に履歴予約）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "リネーム成功")
    public ResponseEntity<ApiResponse<TeamResponse>> renameSlug(
            @PathVariable String slug, @Valid @RequestBody RenameSlugRequest req) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: 当該チームの ADMIN/DEPUTY 相当のみ許可（独自 gate を作らず checkAdminOrAbove に委譲）
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(teamClosurePolicy.applySupporterCount(teamService.renameSlug(id, req.getNewSlug())));
    }

    @DeleteMapping("/{slug}")
    @Operation(summary = "チーム削除（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない")
    public ResponseEntity<Void> deleteTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // F00 正準: 当該チームの ADMIN/DEPUTY 相当のみ許可（兄弟 EP renameSlug と同じ流儀）。
        accessControlService.checkAdminOrAbove(userId, id, SCOPE_TYPE);
        teamService.deleteTeam(id, userId);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // メンバー管理
    // ========================================

    @GetMapping("/{slug}/members")
    @Operation(summary = "チームメンバー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み")
    public ResponseEntity<PagedResponse<MemberResponse>> getMembers(
            @PathVariable String slug, Pageable pageable) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: メンバー一覧はチーム本体と同じ visibility ラダーで保護する。
        // 非メンバーがメンバー情報（userId/displayName/role/joinedAt）を列挙する漏洩を塞ぐ。
        contentVisibilityChecker.assertCanView(
                ReferenceType.TEAM, id, SecurityUtils.getCurrentUserIdOrNull());
        PagedResponse<MemberResponse> members = teamService.getMembers(id, pageable);
        return ResponseEntity.ok(PagedResponse.of(
                attachPermissionGroupsForAdminViewer(id, members.getData()), members.getMeta()));
    }

    /**
     * 対象チームの ADMIN/DEPUTY_ADMIN 割当を持つ閲覧者にだけ、各メンバーの割当済み権限グループを載せる
     * （権限グループ一覧 API と同じ {@code isAdminOrAbove}。{@code hasRoleOrAbove} は所属の無い SYSTEM_ADMIN でも真になるため使わない）
     * （F01.2 02_api_design.md の返却フィールドのロール別制限。F01.2.1 8-D）。
     *
     * <p>権限グループは DEPUTY_ADMIN・MEMBER にだけ割り当てられるので、それ以外のロールは空配列。
     * 割当は 1 回の一括取得で解決し（N+1 にしない）、チーム内のグループ以外は混ぜない。
     * 一般メンバー・非メンバーには載せない（null のまま・JSON にも出ない）。</p>
     */
    private List<MemberResponse> attachPermissionGroupsForAdminViewer(Long teamId, List<MemberResponse> members) {
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        if (viewerId == null || members.isEmpty()
                || !accessControlService.isAdminOrAbove(viewerId, teamId, SCOPE_TYPE)) {
            return members;
        }
        var groupsByUser = permissionGroupService.findAssignedGroupsByUser(
                teamId, SCOPE_TYPE, members.stream().map(MemberResponse::getUserId).toList());
        return members.stream()
                .map(member -> member.withPermissionGroups(
                        "DEPUTY_ADMIN".equals(member.getRoleName()) || "MEMBER".equals(member.getRoleName())
                                ? groupsByUser.getOrDefault(member.getUserId(), List.of())
                                : List.of()))
                .toList();
    }

    @GetMapping("/{slug}/members/all")
    @Operation(summary = "チームメンバー全件一括取得",
            description = "全メンバーを 1 レスポンスで返す（CMP-260912-1525）。"
                    + "ページング経路はページ要求ごとに所属情報を全件走査するため、"
                    + "全員を必要とする画面が全ページをめくると総処理量が人数の二乗になる。"
                    + "本 EP は走査を 1 回に固定する。認可・返却項目はページング経路と同一。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<List<MemberResponse>>> getAllTeamMembers(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: ページング経路 getMembers と同一の visibility ラダーで保護する。
        // 一括化しても露出する情報は増えないため、認可条件も同じで揃える。
        contentVisibilityChecker.assertCanView(
                ReferenceType.TEAM, id, SecurityUtils.getCurrentUserIdOrNull());
        return ResponseEntity.ok(ApiResponse.of(
                attachPermissionGroupsForAdminViewer(id, teamService.getAllMembers(id))));
    }

    @PatchMapping("/{slug}/members/{userId}/role")
    @Operation(summary = "メンバーロール変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<Void> changeRole(
            @PathVariable String slug, @PathVariable Long userId,
            @Valid @RequestBody RoleChangeRequest req) {
        Long id = teamService.resolveTeamId(slug);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 当該チームの ADMIN/DEPUTY_ADMIN のみロール変更可。
        accessControlService.checkAdminOrAbove(currentUserId, id, SCOPE_TYPE);
        roleService.changeRole(id, SCOPE_TYPE, userId, req, currentUserId);
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/{slug}/members/{userId}")
    @Operation(summary = "メンバー除名")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "除名成功")
    public ResponseEntity<Void> removeMember(
            @PathVariable String slug, @PathVariable Long userId) {
        Long id = teamService.resolveTeamId(slug);
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 当該チームの ADMIN/DEPUTY_ADMIN のみ除名可。
        accessControlService.checkAdminOrAbove(operatorUserId, id, SCOPE_TYPE);
        roleService.removeMember(id, SCOPE_TYPE, userId, operatorUserId);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // アーカイブ
    // ========================================

    @PatchMapping("/{slug}/archive")
    @Operation(summary = "チームアーカイブ（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "アーカイブ成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない")
    public ResponseEntity<Void> archiveTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: 当該チームの ADMIN/DEPUTY 相当のみ許可（兄弟 EP renameSlug と同じ流儀）。
        // 組織側の archiveOrganization と異なり、TeamService#archiveTeam は
        // SystemAdminDashboardController と共有していない（本 Controller が唯一の呼び出し元）。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        teamService.archiveTeam(id);
        return ResponseEntity.ok().build();
    }

    @PatchMapping("/{slug}/unarchive")
    @Operation(summary = "チームアーカイブ解除（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "アーカイブ解除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない")
    public ResponseEntity<Void> unarchiveTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: 当該チームの ADMIN/DEPUTY 相当のみ許可（archiveTeam と対称）。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        teamService.unarchiveTeam(id);
        return ResponseEntity.ok().build();
    }

    // ========================================
    // フォロー（SUPPORTER）
    // ========================================

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーターは範囲外（CMP-261010-1128 の入口もメソッド単位で閉じる）
    @GetMapping("/{slug}/supporter-entry")
    @Operation(operationId = "getTeamSupporterEntry", summary = "チームサポーター申請の入口（CMP-261010-1128）",
            description = "チームを閲覧できない利用者にも、受け入れ ON の限定公開・PUBLIC のチームなら名前と本人の申請状態だけを返す。"
                    + "資格が無ければ（不在・削除・アーカイブ・プロビジョニング前・受け入れ OFF・メンバー限定・ブロック済み）理由を問わず"
                    + "不在の slug と同じ 404。呼び出し者のロールで応答は変わらない。入口 GET と申請 POST は利用者単位の共通枠で"
                    + "1 時間 30 回まで（超過は 429）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "入口資格あり")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "入口資格なし（不在の slug と同一の応答）",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
            description = "入口 GET と申請 POST の共通枠（利用者単位・1 時間 30 回）の超過。共通のレート制限フィルタが Controller より前に返す",
            headers = @io.swagger.v3.oas.annotations.headers.Header(name = "Retry-After", description = "再試行までの秒数"),
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = RateLimitExceededResponse.class)))
    public ResponseEntity<ApiResponse<SupporterEntryResponse>> getSupporterEntry(@PathVariable String slug) {
        Long userId = SecurityUtils.getCurrentUserId();
        // slug の解決から入口資格の判定までを門の固定の問い合わせ 1 本で行う（Controller で slug を解決しない。G3）
        SupporterEntryAccessGate.SupporterEntryTarget target =
                supporterEntryAccessGate.requireEntry(SCOPE_TYPE, slug, userId);
        String followStatus = supporterService.getFollowStatus(userId, SCOPE_TYPE, target.scopeId()).getData().status();
        return ResponseEntity.ok(ApiResponse.of(new SupporterEntryResponse(SCOPE_TYPE, target.name(), followStatus)));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @PostMapping("/{slug}/follow")
    @Operation(summary = "チームサポーター申請（PUBLIC は自動承認 ON→即時承認・OFF→PENDING、限定公開は常に PENDING）",
            description = "PUBLIC のチームは自動承認の設定に従い、ON なら即時承認（SUPPORTER 在籍・status=APPROVED）、OFF なら PENDING の申請を作る。"
                    + "限定公開（GUESTS_AND_ABOVE・SUPPORTERS_AND_ABOVE）で受け入れ ON のチームへの申請は、自動承認の設定にかかわらず常に手動承認（status=PENDING。"
                    + "CMP-261010-1128 御裁可 A1）。入口 GET と申請 POST は利用者単位の共通枠で 1 時間 30 回まで（超過は 429）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201",
            description = "申請成功（PUBLIC の自動承認 ON は APPROVED、それ以外は PENDING）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "閲覧できず入口資格もない、または限定公開の拒否（アーカイブ・メンバー限定・受け入れ OFF・ブロック済み）は VISIBILITY_001 / "
                    + "PUBLIC のブロック済みは TEAM_004 / 閲覧者で受け入れ無効は MEMBERSHIP_SUPPORTER_DISABLED / "
                    + "運営アカウントは MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み（TEAM_001）",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "在籍済み（SUPPORTER_002）/ 申請済み（SUPPORTER_001）",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
            description = "入口 GET と申請 POST の共通枠（利用者単位・1 時間 30 回）の超過。共通のレート制限フィルタが Controller より前に返す",
            headers = @io.swagger.v3.oas.annotations.headers.Header(name = "Retry-After", description = "再試行までの秒数"),
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = RateLimitExceededResponse.class)))
    public ResponseEntity<ApiResponse<FollowStatusResponse>> followTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // F00 正準: サポーター自己登録は「当該チームを閲覧できる利用者」、または CMP-261010-1128 の入口資格（受け入れ ON の
        // 限定公開）のある利用者に限る。閲覧の判定は兄弟 EP と同じ visibility ラダーへ委譲し、どちらでもなければ従来どおり 403。
        // 入口資格での申請は受け入れ ON を門が確かめ済み。ブロック・公開範囲の最終判定は Service の関所がロックして読んだ値で行う。
        if (supporterEntryAccessGate.requireViewerOrEntryEligible(SCOPE_TYPE, id, userId)
                == SupporterEntryAccessGate.ApplicantAccess.VIEWER) {
            // 運営者が受け入れを無効化しているチームへの閲覧者の自己登録は拒否する（従来どおり MEMBERSHIP_SUPPORTER_DISABLED）。
            teamService.assertSupporterEnabled(id);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(PlatformAccountAffiliationPolicy.callJudged(
                        platformAccountAffiliationPolicy.judge(List.of(userId)),
                        () -> supporterService.follow(userId, SCOPE_TYPE, id)));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @SelfScopedEndpoint("SupporterService#unfollow は SecurityUtils.getCurrentUserId() 自身の"
            + "フォロー関係のみを解除し、他人のフォロー関係を指定する余地が無い")
    @DeleteMapping("/{slug}/follow")
    @Operation(summary = "チームサポーター解除・申請取消（APPROVED/PENDING どちらも取消可）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "解除成功")
    public ResponseEntity<Void> unfollowTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        supporterService.unfollow(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, id);
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @SelfScopedEndpoint("SupporterService#getFollowStatus は SecurityUtils.getCurrentUserId() と"
            + "対象チームの間の自分自身のフォロー関係のみを返し、他人のフォロー状態を"
            + "指定する余地が無い")
    @GetMapping("/{slug}/follow/status")
    @Operation(summary = "チームサポーター申請状態取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<FollowStatusResponse>> getFollowStatus(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        return ResponseEntity.ok(
                supporterService.getFollowStatus(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, id));
    }

    // ========================================
    // サポーター管理（管理者向け）
    // ========================================

    // 認可根治戦役 Wave3-B5: 以下 7EP は「サポーター管理（管理者向け）」区画に属し、
    // 申請者の個人情報（氏名・メッセージ）や承認/却下操作を扱うため checkAdminOrAbove で保護する
    // （非会員/一般メンバーの無防備アクセスを根治。SupporterService 側は既に
    // applicationId ↔ scope の不一致を SUPPORTER_003 として存在秘匿する実装済み・BOLA対策は温存）。

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @GetMapping("/{slug}/supporters")
    @Operation(summary = "承認済みサポーター一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<SupporterResponse>> getSupporters(
            @PathVariable String slug, Pageable pageable) {
        Long id = teamService.resolveTeamId(slug);
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(supporterService.getSupporters(SCOPE_TYPE, id, pageable));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @GetMapping("/{slug}/supporter-applications")
    @Operation(summary = "サポーター申請一覧（status 省略時は全ステータス）",
            description = "status を指定するとその状態の申請だけを返す（管理パネルは PENDING を指定する。CMP-261010-1127）。"
                    + "並びは created_at の新しい順・同時刻は id の大きい順に固定し、sort の指定は使わない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "status が定義されていない値（COMMON_001）")
    public ResponseEntity<PagedResponse<SupporterApplicationResponse>> getSupporterApplications(
            // slug は ScopeSlugIdConverter が直前リテラルからチームの ID へ解決する（G3。Controller で手動解決しない）
            @io.swagger.v3.oas.annotations.Parameter(name = "slug", in = io.swagger.v3.oas.annotations.enums.ParameterIn.PATH,
                    schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string"))
            @PathVariable("slug") Long id,
            @io.swagger.v3.oas.annotations.Parameter(description = "絞り込む状態（PENDING / APPROVED / REJECTED）。省略時は全状態",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            allowableValues = {"PENDING", "APPROVED", "REJECTED"}))
            @RequestParam(name = "status", required = false) String status,
            Pageable pageable) {
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(supporterApplicationListFacade.getApplications(SCOPE_TYPE, id,
                status == null ? null : EnumInputParser.parse(SupporterApplicationStatus.class, status, "status"), pageable));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/{applicationId}/approve")
    @Operation(summary = "サポーター申請を個別承認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "承認成功")
    public ResponseEntity<Void> approveSupporterApplication(
            @PathVariable String slug, @PathVariable Long applicationId) {
        Long id = teamService.resolveTeamId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        // CMP-261010-1128 §2.3: スコープで絞った (applicationId, userId) の投影を取引の外で 1 回だけ取り、その申請者で運営アカウントを
        // 判定し、同じ投影を承認へ渡す（判定した申請者と処理する申請者を構成上一致させる）。
        ApplicantProjection projection = supporterService.findApplicantProjection(List.of(applicationId), SCOPE_TYPE, id);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(projection.userIds()),
                () -> supporterService.approve(applicationId, SCOPE_TYPE, id, projection));
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/{applicationId}/reject")
    @Operation(summary = "サポーター申請を個別却下")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "却下成功")
    public ResponseEntity<Void> rejectSupporterApplication(
            @PathVariable String slug, @PathVariable Long applicationId) {
        Long id = teamService.resolveTeamId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        supporterService.reject(applicationId, SCOPE_TYPE, id);
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/bulk-approve")
    @Operation(summary = "サポーター申請を一括承認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "一括承認成功")
    public ResponseEntity<Void> bulkApproveSupporterApplications(
            @PathVariable String slug, @Valid @RequestBody BulkApproveRequest request) {
        Long id = teamService.resolveTeamId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        // CMP-261010-1128 §2.3: 個別承認と同じく、投影を 1 回だけ取り、判定と処理に同じ投影を使う。
        ApplicantProjection projection = supporterService.findApplicantProjection(
                request.getApplicationIds(), SCOPE_TYPE, id);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(projection.userIds()),
                () -> supporterService.bulkApprove(request, SCOPE_TYPE, id, projection));
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @GetMapping("/{slug}/supporter-settings")
    @Operation(summary = "サポーター設定取得（自動承認ON/OFF）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<SupporterSettingsResponse>> getSupporterSettings(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(ApiResponse.of(supporterService.getSettings(SCOPE_TYPE, id)));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→チームのフォロー）は範囲外
    @PutMapping("/{slug}/supporter-settings")
    @Operation(summary = "サポーター設定更新（自動承認ON/OFF）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<SupporterSettingsResponse>> updateSupporterSettings(
            @PathVariable String slug, @RequestBody UpdateSupporterSettingsRequest request) {
        Long id = teamService.resolveTeamId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(ApiResponse.of(supporterService.updateSettings(SCOPE_TYPE, id, request)));
    }

    // ========================================
    // 招待トークン
    // ========================================

    @PostMapping("/{slug}/invite-tokens")
    @Operation(summary = "招待トークン作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<InviteTokenIssuedResponse>> createInviteToken(
            @PathVariable String slug, @Valid @RequestBody CreateInviteTokenRequest req) {
        Long id = teamService.resolveTeamId(slug);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(inviteService.createInviteToken(id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId()));
    }

    @GetMapping("/{slug}/invite-tokens")
    @Operation(summary = "招待トークン一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<InviteTokenResponse>>> getInviteTokens(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        // （InviteService 側の checkAdminOrAbove は role ドメインの既存の判定として残る）
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(ApiResponse.of(
                inviteService.getInviteTokens(id, SCOPE_TYPE, SecurityUtils.getCurrentUserId())));
    }

    @DeleteMapping("/{slug}/invite-tokens/{tokenId}")
    @Operation(summary = "招待トークン失効")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "失効成功")
    public ResponseEntity<Void> revokeInviteToken(
            @PathVariable String slug, @PathVariable Long tokenId) {
        inviteService.revokeInviteToken(tokenId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // 権限グループ
    // ========================================

    @GetMapping("/{slug}/permission-groups")
    @Operation(summary = "権限グループ一覧（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該チームの ADMIN/DEPUTY でない")
    public ResponseEntity<ApiResponse<List<PermissionGroupResponse>>> getPermissionGroups(
            @PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: 権限グループはチームの権限設計そのものであり、作成/更新/削除
        //（PermissionGroupService 側で checkAdminOrAbove 済み）と同じ粒度で読み取りも保護する。
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(ApiResponse.of(
                permissionGroupService.getPermissionGroups(id, SCOPE_TYPE)));
    }

    @PostMapping("/{slug}/permission-groups")
    @Operation(summary = "権限グループ作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> createPermissionGroup(
            @PathVariable String slug, @Valid @RequestBody PermissionGroupRequest req) {
        Long id = teamService.resolveTeamId(slug);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(permissionGroupService.createPermissionGroup(id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId()));
    }

    @PatchMapping("/{slug}/permission-groups/{groupId}")
    @AuthorizedInService
    @Operation(summary = "権限グループ更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> updatePermissionGroup(
            @PathVariable String slug, @PathVariable Long groupId,
            @Valid @RequestBody PermissionGroupRequest req) {
        return ResponseEntity.ok(
                permissionGroupService.updatePermissionGroup(groupId, req, SecurityUtils.getCurrentUserId()));
    }

    @DeleteMapping("/{slug}/permission-groups/{groupId}")
    @AuthorizedInService
    @Operation(summary = "権限グループ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePermissionGroup(
            @PathVariable String slug, @PathVariable Long groupId) {
        permissionGroupService.deletePermissionGroup(groupId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{slug}/members/{userId}/permission-groups")
    @Operation(summary = "ユーザー権限グループ割当")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "割当成功")
    public ResponseEntity<Void> assignUserPermissionGroups(
            @PathVariable String slug, @PathVariable Long userId,
            @Valid @RequestBody UserPermissionGroupAssignRequest req) {
        Long id = teamService.resolveTeamId(slug);
        permissionGroupService.assignUserPermissionGroups(
                userId, id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok().build();
    }

    // ========================================
    // ブロック
    // ========================================

    @GetMapping("/{slug}/blocks")
    @Operation(summary = "ブロック一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<BlockResponse>>> getBlocks(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // CMP-261124-0159: 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取り。ADMIN / DEPUTY_ADMIN の判定
        // （user_roles だけを見る）に親チーム上限を AND し、在籍を失ってロールだけ残った元管理者を非公開チームでは部外者と同一の 403 にする。
        // （BlockService 側の checkAdminOrAbove は role ドメインの既存の判定として残る）
        requireScopeAdminForContent(id);
        return ResponseEntity.ok(ApiResponse.of(
                blockService.getBlocks(id, SCOPE_TYPE, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/{slug}/blocks")
    @Operation(summary = "ユーザーブロック")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "ブロック成功")
    public ResponseEntity<ApiResponse<BlockResponse>> blockUser(
            @PathVariable String slug, @Valid @RequestBody BlockRequest req) {
        Long id = teamService.resolveTeamId(slug);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(blockService.blockUser(id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId()));
    }

    @DeleteMapping("/{slug}/blocks/{userId}")
    @Operation(summary = "ユーザーブロック解除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "ブロック解除成功")
    public ResponseEntity<Void> unblockUser(
            @PathVariable String slug, @PathVariable Long userId) {
        Long id = teamService.resolveTeamId(slug);
        Long unblockedBy = SecurityUtils.getCurrentUserIdOrNull();
        blockService.unblockUser(id, SCOPE_TYPE, userId, unblockedBy);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // 自分の権限・退会・オーナー譲渡
    // ========================================

    @GetMapping("/{slug}/me/permissions")
    @Operation(summary = "自分の有効権限取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<EffectivePermissionsResponse>> getMyPermissions(
            @PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // CMP-261124-0159 PR-ALIC-BE（F00 §20.2 規則 9）: 権限の解決は user_roles を見るため、非公開チームで在籍を失ってロールだけが
        // 残った元管理者に ADMIN と全権限を返し、画面が管理者の導線を出す根拠になっていた。親チーム上限（区分 (b)。docs/security/03
        // §3.6 により SYSTEM_ADMIN も免除しない）を越えるチームでは、部外者が受け取るのと同じ形（ロールなし・権限なし・管理者でない）を返す。
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, id, SCOPE_TYPE)) {
            return ResponseEntity.ok(ApiResponse.of(
                    new EffectivePermissionsResponse(null, List.of(), false, false, false, false, false, false, false)));
        }
        List<String> permissions = roleService.resolveEffectivePermissions(userId, id, SCOPE_TYPE);
        String roleName = accessControlService.getRoleName(userId, id, SCOPE_TYPE);
        boolean scopeAdmin = accessControlService.isAdmin(userId, id, SCOPE_TYPE);
        boolean canGrantAdminOnly = accessControlService.canActAsScopeAdminOnly(userId, id, SCOPE_TYPE);
        boolean canCreateVoteSession = accessControlService.hasAdminOrPermissionInScope(
                userId, id, SCOPE_TYPE, "MANAGE_VOTES");
        boolean scopeAdminOrDeputy = accessControlService.isAdminOrAbove(userId, id, SCOPE_TYPE);
        // CMP-261225-0240: 予約管理の可否は門と同じ判定（ADMIN か MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN、かつ在籍中）
        boolean canManageReservations = reservationManageAccessGate.canManage(userId, id);
        // CMP-261217-1436: 募集管理の可否は門と同じ判定（ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN、かつ在籍中）
        boolean canManageRecruitments = recruitmentManageAccessGate.canManage(userId, RecruitmentScopeType.TEAM, id);
        // CMP-261020-1531: クイック確認の管理可否は送信・宛先プレビューの門と同じ判定
        boolean canManageConfirmable = accessControlService.hasAdminOrPermissionInScope(
                userId, id, SCOPE_TYPE, "SEND_NOTIFICATION");
        return ResponseEntity.ok(ApiResponse.of(
                new EffectivePermissionsResponse(roleName, permissions, scopeAdmin, canGrantAdminOnly,
                        canCreateVoteSession, scopeAdminOrDeputy, canManageReservations, canManageRecruitments,
                        canManageConfirmable)));
    }

    /**
     * 呼び出し者自身を当該チームから退会させる。
     *
     * <p>認可は {@code RoleService#leaveScope} が担う。同メソッドは
     * {@code (userId, scopeId, scopeType)} の複合キーで {@code user_roles} を引き、
     * 行が無ければ {@code ROLE_001} を送出する＝<b>自分の所属行しか操作できない</b>
     * （認可根治戦役の判定規律「リポジトリ引きの時点で currentUserId と複合キー化」に合致）。
     * 対象ユーザーは常に {@code SecurityUtils.getCurrentUserId()} であり、path から与えられない。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/{slug}/me")
    @Operation(summary = "チーム退会")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "退会成功")
    public ResponseEntity<Void> leaveTeam(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        roleService.leaveScope(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // チーム所属組織一覧
    // ========================================

    @GetMapping("/{slug}/organizations")
    @Operation(summary = "チーム所属組織一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<List<TeamOrgSummaryResponse>>> getOrganizations(@PathVariable String slug) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: チームの所属関係はチーム本体・メンバー一覧と同じ visibility ラダーで保護する
        //（兄弟 EP getTeam / getMembers と同じ流儀）。
        Long requesterId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.TEAM, id, requesterId);
        // F01.2.1 §3.1・AC-F10: 自チームのグループ名はチームの MEMBER 以上（と SYSTEM_ADMIN）にだけ見せる
        boolean viewerSeesGroup = requesterId != null
                && (accessControlService.isSystemAdmin(requesterId)
                        || accessControlService.hasRoleOrAbove(requesterId, id, SCOPE_TYPE, "MEMBER"));
        return ResponseEntity.ok(ApiResponse.of(teamOrgSummaryService.list(id, viewerSeesGroup)));
    }

    // ========================================
    // チームの復元（SYSTEM_ADMIN専用）
    // ========================================

    @PatchMapping("/{slug}/restore")
    @Operation(summary = "チーム復元（SYSTEM_ADMINのみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "復元成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "SYSTEM_ADMIN でない（当該チームの ADMIN であっても不可）")
    public ResponseEntity<Void> restoreTeam(@PathVariable String slug) {
        // 本 EP は SYSTEM_ADMIN 専用（@Operation summary・TeamService#restoreTeam の宣言どおり）。
        // チーム ADMIN に開放すると自チームを任意に復活させられるため checkAdminOrAbove では緩すぎる。
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkSystemAdmin(userId);
        Long id = teamService.resolveTeamIdForRestore(slug);
        teamRestoreService.restoreTeam(id, userId);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // F04.4 / F01.7 Phase 2: チームフォロワー一覧
    // ========================================

    /**
     * チームのフォロワー一覧を取得する。
     */
    @GetMapping("/{slug}/followers")
    @Operation(summary = "チームフォロワー一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "チームが存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<List<FollowResponse>>> getTeamFollowers(
            @PathVariable String slug,
            @RequestParam(defaultValue = "20") int size) {
        Long id = teamService.resolveTeamId(slug);
        // F00 正準: フォロワー一覧も個人（userId/表示名）の列挙であり、
        // メンバー一覧（getMembers）と同じ visibility ラダーで保護する。
        contentVisibilityChecker.assertCanView(
                ReferenceType.TEAM, id, SecurityUtils.getCurrentUserIdOrNull());
        List<FollowResponse> followers = followService.getTeamFollowers(id, size, teamClosurePolicy.isClosed());
        return ResponseEntity.ok(ApiResponse.of(followers));
    }

    /**
     * 管理者向けの中身（申請者・サポーター・ブロック・招待・権限設計）の読み取りの認可（CMP-261124-0159）。
     * PR-SA の {@link ScopeContentAccessGate#isScopeAdminOrAbove}（ADMIN / DEPUTY_ADMIN の判定に親チーム上限を AND。
     * 在籍を失ってロールだけ残った元管理者は非公開チームで不可。認証済みの閲覧者本人の読み取りでは SYSTEM_ADMIN の既存許可を維持）に寄せる。
     * 拒否は従来の checkAdminOrAbove と同じ 403（COMMON_002）。
     */
    private void requireScopeAdminForContent(Long teamId) {
        if (!scopeContentAccessGate.isScopeAdminOrAbove(SecurityUtils.getCurrentUserId(), teamId, SCOPE_TYPE)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
