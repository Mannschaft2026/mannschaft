package com.mannschaft.app.organization.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.dto.SlugAvailabilityResponse;
import com.mannschaft.app.organization.service.OrgTeamListService;
import com.mannschaft.app.organization.service.OrganizationDetailFacade;
import com.mannschaft.app.organization.service.OrganizationRestoreService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.member.MemberSubtabKey;
import com.mannschaft.app.member.service.MemberSubtabVisibilityService;
import com.mannschaft.app.organization.dto.AncestorsResponse;
import com.mannschaft.app.organization.dto.ChildrenResponse;
import com.mannschaft.app.organization.dto.CreateOrganizationRequest;
import com.mannschaft.app.organization.dto.OrgAllMembersResponse;
import com.mannschaft.app.organization.dto.OrgTeamSummaryResponse;
import com.mannschaft.app.organization.dto.OrganizationResponse;
import com.mannschaft.app.organization.dto.OrganizationSummaryResponse;
import com.mannschaft.app.organization.dto.RenameSlugRequest;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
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
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate;
import com.mannschaft.app.role.dto.InviteTokenIssuedResponse;
import com.mannschaft.app.role.dto.InviteTokenResponse;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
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
import java.util.UUID;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.ratelimit.RateLimitExceededResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * 組織管理コントローラー。
 * 組織のCRUD・アーカイブ・メンバー管理・招待・権限グループ・ブロックのエンドポイントを提供する。
 */
@RestController
@RequestMapping("/api/v1/organizations")
@Tag(name = "組織管理")
@RequiredArgsConstructor
public class OrganizationController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final OrganizationService organizationService;
    private final OrganizationRestoreService organizationRestoreService;
    /** 組織詳細（サポーター数の合成込み。CMP-261004-1942）。トランザクションの外で各ドメインを順に呼ぶ。 */
    private final OrganizationDetailFacade organizationDetailFacade;
    private final RoleService roleService;
    private final AccessControlService accessControlService;
    /** 募集管理の門（CMP-261217-1436。me/permissions の canManageRecruitments を門と同じ値にする）。 */
    private final RecruitmentManageAccessGate recruitmentManageAccessGate;
    private final OrgTeamListService orgTeamListService;
    private final InviteService inviteService;
    private final PermissionGroupService permissionGroupService;
    private final BlockService blockService;
    private final SupporterService supporterService;
    /** サポーター申請の入口の門（CMP-261010-1128。slug から入口資格までを固定の問い合わせで判定する）。 */
    private final SupporterEntryAccessGate supporterEntryAccessGate;
    private final SupporterApplicationListFacade supporterApplicationListFacade;
    /** 運営アカウントの所属禁止の判定を取引の外で済ませる（organization / supporter の取引を role へ越境させない。D-3T）。 */
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final MemberSubtabVisibilityService memberSubtabVisibilityService;


    // ========================================
    // 組織 CRUD
    // ========================================

    /**
     * 組織を作成する。
     *
     * <p>親組織（{@code parentOrganizationId}）を指定する場合は、
     * <b>指定した親組織が実在すること</b>（不在は {@code ORG_001} → 404）と、
     * <b>操作者がその親組織の ADMIN/DEPUTY 相当であること</b>（不足は {@code COMMON_002} → 403）を要求する。
     * 判定は同クラスの兄弟 EP（{@code renameSlug} / {@code deleteOrganization} 等）と同じ
     * {@code AccessControlService.checkAdminOrAbove} に委譲し、独自 gate を作らない（F00 正準）。</p>
     *
     * <p>親組織の指定が無い（null）場合は従来どおり認可を要求せず、認証済みユーザーであれば作成できる。
     * 大多数の組織作成はこの経路であり、ここに認可を課すと正常系を壊す。</p>
     */
    @PostMapping
    @Operation(summary = "組織作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "指定した親組織の ADMIN/DEPUTY 権限がない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "指定した親組織が存在しない / 論理削除済み")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "柱③-A: 同名候補が存在し確認が必要（confirmDuplicate 未指定、または"
                    + " fingerprint 不一致＝確認後に新たな同名が出現）。候補一覧・fingerprint を返す",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            implementation = com.mannschaft.app.common.duplicatename
                                    .DuplicateNameConfirmationErrorResponse.class)))
    public ResponseEntity<ApiResponse<OrganizationResponse>> createOrganization(
            @Valid @RequestBody CreateOrganizationRequest req) {
        Long userId = SecurityUtils.getCurrentUserId();
        Long parentOrgId = req.getParentOrganizationId();
        if (parentOrgId != null) {
            // 親組織の実在確認（不在は 404 で秘匿）→ 親組織 ADMIN/DEPUTY 相当の権限確認（403）の順。
            organizationService.assertOrganizationExists(parentOrgId);
            accessControlService.checkAdminOrAbove(userId, parentOrgId, SCOPE_TYPE);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(PlatformAccountAffiliationPolicy.callJudged(
                        platformAccountAffiliationPolicy.judge(List.of(userId)),
                        () -> organizationService.createOrganization(userId, req)));
    }

    /**
     * 組織をキーワード検索する。
     *
     * <p>結果は <b>PUBLIC かつ未アーカイブ</b>の組織のみに限定される（可視性フィルタは
     * {@code OrganizationRepository#searchByKeyword} のクエリが担保。論理削除は
     * {@code @SQLRestriction} が除外）。未認証でも呼べる公開検索であるため、
     * チームの {@code searchPublicTeams} と同じく「公開スコープのみ」という最も安全側の流儀に揃える。</p>
     */
    // SecurityConfig の anyRequest().authenticated() で認証必須。結果は PUBLIC かつ未アーカイブの
    // 組織のみ（OrganizationRepository#searchByKeyword のクエリ担保）で、呼び出し元のユーザー固有情報は含まない。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/search")
    @Operation(summary = "組織検索（PUBLIC かつ未アーカイブの組織のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<OrganizationSummaryResponse>> searchOrganizations(
            @RequestParam(required = false) String keyword, Pageable pageable) {
        return ResponseEntity.ok(organizationService.searchOrganizations(keyword, pageable));
    }

    // SecurityConfig の anyRequest().authenticated() で認証必須。slug の重複可否のみを返し、
    // ユーザー固有情報は含まない（全認証済みユーザーに同一の判定結果）。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @GetMapping("/slug-available")
    @Operation(summary = "slug 可用性チェック（作成前のリアルタイム検証・村方式統一）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "判定結果")
    public ResponseEntity<ApiResponse<SlugAvailabilityResponse>> checkSlugAvailability(
            @RequestParam String slug) {
        return ResponseEntity.ok(ApiResponse.of(organizationService.checkSlugAvailability(slug)));
    }

    @GetMapping("/{slug}")
    @Operation(summary = "組織取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "組織が存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<OrganizationResponse>> getOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 組織の visibility ラダーを ContentVisibilityChecker に委譲して判定する。
        // PUBLIC は未認証含め公開、PRIVATE は非メンバーに 403、不在は 404。
        contentVisibilityChecker.assertCanView(
                ReferenceType.ORGANIZATION, id, SecurityUtils.getCurrentUserIdOrNull());
        return ResponseEntity.ok(organizationDetailFacade.getOrganization(slug));
    }

    @PatchMapping("/{slug}")
    @Operation(summary = "組織更新（ADMIN/DEPUTY のみ）",
            description = "指定した項目だけを変える（null・未指定は変えない）。visibility は PUBLIC / PRIVATE、supporterEnabled は"
                    + "サポーターの自己登録の受け付け。要求全体で version を照合し、古ければ何も変えずに 409（CMP-261010-1127）。"
                    + "応答の metadata.version は更新後の版（値が変わらなければ版は進まない）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "version が無い、または visibility などの値が不正（COMMON_001）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該組織の ADMIN/DEPUTY でない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "version が古い（COMMON_003）。何も変更しない")
    public ResponseEntity<ApiResponse<OrganizationResponse>> updateOrganization(
            @PathVariable String slug, @Valid @RequestBody UpdateOrganizationRequest req) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 組織そのものの設定変更は当該組織の ADMIN/DEPUTY 相当のみ許可する
        // （同一クラスの兄弟 EP renameSlug と同じ流儀に揃える）。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(organizationDetailFacade.updateOrganization(id, req));
    }

    @PutMapping("/{slug}/slug")
    @Operation(summary = "組織 slug リネーム（ADMIN/DEPUTY のみ・旧slugは301解決用に履歴予約）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "リネーム成功")
    public ResponseEntity<ApiResponse<OrganizationResponse>> renameSlug(
            @PathVariable String slug, @Valid @RequestBody RenameSlugRequest req) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 当該組織の ADMIN/DEPUTY 相当のみ許可（独自 gate を作らず checkAdminOrAbove に委譲）
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(organizationDetailFacade.renameSlug(id, req.getNewSlug()));
    }

    @DeleteMapping("/{slug}")
    @Operation(summary = "組織削除（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該組織の ADMIN/DEPUTY でない")
    public ResponseEntity<Void> deleteOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // F00 正準: 当該組織の ADMIN/DEPUTY 相当のみ許可（兄弟 EP renameSlug と同じ流儀）
        accessControlService.checkAdminOrAbove(userId, id, SCOPE_TYPE);
        organizationService.deleteOrganization(id, userId);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // メンバー管理
    // ========================================

    @GetMapping("/{slug}/members")
    @Operation(summary = "組織メンバー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "組織が存在しない / 論理削除済み")
    public ResponseEntity<PagedResponse<MemberResponse>> getMembers(
            @PathVariable String slug, Pageable pageable) {
        Long id = organizationService.resolveOrgId(slug);
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        // F00 正準: メンバー一覧は組織本体と同じ visibility ラダーで保護する。
        // 非メンバーがメンバー情報を列挙する漏洩を塞ぐ。
        contentVisibilityChecker.assertCanView(
                ReferenceType.ORGANIZATION, id, viewerId);
        // CMP-260919-1140 Phase 1: メンバー統合画面「一覧」サブタブの外側の門（管理者が設定した min_role）。
        // 既定値（MEMBER）の場合は非メンバーが 403 になる現状挙動と等価。
        memberSubtabVisibilityService.assertViewable(
                viewerId, ScopeType.ORGANIZATION, id, MemberSubtabKey.MEMBER_LIST);
        var page = organizationService.getMembers(id, pageable);
        if (viewerId == null || page.getData().isEmpty()
                || !accessControlService.isAdminOrAbove(viewerId, id, SCOPE_TYPE)) {
            return ResponseEntity.ok(page);
        }

        var groupsByUser = permissionGroupService.findAssignedGroupsByUser(
                id, SCOPE_TYPE, page.getData().stream().map(MemberResponse::getUserId).toList());
        var members = page.getData().stream()
                .map(member -> member.withPermissionGroups(
                        "DEPUTY_ADMIN".equals(member.getRoleName()) || "MEMBER".equals(member.getRoleName())
                                ? groupsByUser.getOrDefault(member.getUserId(), List.of())
                                : List.of()))
                .toList();
        return ResponseEntity.ok(PagedResponse.of(members, page.getMeta()));
    }

    @PatchMapping("/{slug}/members/{userId}/role")
    @Operation(summary = "メンバーロール変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<Void> changeRole(
            @PathVariable String slug, @PathVariable Long userId,
            @Valid @RequestBody RoleChangeRequest req) {
        Long id = organizationService.resolveOrgId(slug);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 当該組織の ADMIN/DEPUTY_ADMIN のみロール変更可。
        accessControlService.checkAdminOrAbove(currentUserId, id, SCOPE_TYPE);
        roleService.changeRole(id, SCOPE_TYPE, userId, req, currentUserId);
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/{slug}/members/{userId}")
    @Operation(summary = "メンバー除名")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "除名成功")
    public ResponseEntity<Void> removeMember(
            @PathVariable String slug, @PathVariable Long userId) {
        Long id = organizationService.resolveOrgId(slug);
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 当該組織の ADMIN/DEPUTY_ADMIN のみ除名可。
        accessControlService.checkAdminOrAbove(operatorUserId, id, SCOPE_TYPE);
        roleService.removeMember(id, SCOPE_TYPE, userId, operatorUserId);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // アーカイブ
    // ========================================

    @PatchMapping("/{slug}/archive")
    @Operation(summary = "組織アーカイブ（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "アーカイブ成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該組織の ADMIN/DEPUTY でない")
    public ResponseEntity<Void> archiveOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 当該組織の ADMIN/DEPUTY 相当のみ許可（兄弟 EP renameSlug と同じ流儀）。
        // なお SYSTEM_ADMIN による凍結は SystemAdminDashboardController の別 EP
        //（/api/v1/system-admin/** = SecurityConfig で hasRole("SYSTEM_ADMIN")）が担う。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        organizationService.archiveOrganization(id);
        return ResponseEntity.ok().build();
    }

    @PatchMapping("/{slug}/unarchive")
    @Operation(summary = "組織アーカイブ解除（ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "アーカイブ解除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該組織の ADMIN/DEPUTY でない")
    public ResponseEntity<Void> unarchiveOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 当該組織の ADMIN/DEPUTY 相当のみ許可（兄弟 EP renameSlug と同じ流儀）。
        // SYSTEM_ADMIN による凍結解除は SystemAdminDashboardController の別 EP が担う。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        organizationService.unarchiveOrganization(id);
        return ResponseEntity.ok().build();
    }

    // ========================================
    // フォロー（SUPPORTER）
    // ========================================

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーターは範囲外（CMP-261010-1128 の入口もメソッド単位で閉じる）
    @GetMapping("/{slug}/supporter-entry")
    @Operation(operationId = "getOrganizationSupporterEntry", summary = "組織サポーター申請の入口（CMP-261010-1128）",
            description = "組織を閲覧できない利用者にも、受け入れ ON の限定公開・PUBLIC の組織なら名前と本人の申請状態だけを返す。"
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

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @PostMapping("/{slug}/follow")
    @Operation(summary = "組織サポーター申請（PUBLIC は自動承認 ON→即時承認・OFF→PENDING、限定公開は常に PENDING）",
            description = "PUBLIC の組織は自動承認の設定に従い、ON なら即時承認（SUPPORTER 在籍・status=APPROVED）、OFF なら PENDING の申請を作る。"
                    + "限定公開（PRIVATE）で受け入れ ON の組織への申請は、自動承認の設定にかかわらず常に手動承認（status=PENDING。"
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
            description = "組織が存在しない / 論理削除済み（ORG_001）",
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
    public ResponseEntity<ApiResponse<FollowStatusResponse>> followOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        // F00 正準: サポーター自己登録は「当該組織を閲覧できる利用者」、または CMP-261010-1128 の入口資格（受け入れ ON の
        // 限定公開）のある利用者に限る。閲覧の判定は兄弟 EP と同じ visibility ラダーへ委譲し、どちらでもなければ従来どおり 403。
        // 入口資格での申請は受け入れ ON を門が確かめ済み。ブロック・公開範囲の最終判定は Service の関所がロックして読んだ値で行う。
        if (supporterEntryAccessGate.requireViewerOrEntryEligible(SCOPE_TYPE, id, userId)
                == SupporterEntryAccessGate.ApplicantAccess.VIEWER) {
            // 運営者が受け入れを無効化している組織への閲覧者の自己登録は拒否する（従来どおり MEMBERSHIP_SUPPORTER_DISABLED）。
            organizationService.assertSupporterEnabled(id);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(PlatformAccountAffiliationPolicy.callJudged(
                        platformAccountAffiliationPolicy.judge(List.of(userId)),
                        () -> supporterService.follow(userId, SCOPE_TYPE, id)));
    }

    // SupporterService#unfollow が SecurityUtils.getCurrentUserId() のみを対象ユーザーとして
    // (userId, scopeType, scopeId) 複合キーで解除する（他ユーザーのフォロー状態には到達不能）。
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @SelfScopedEndpoint("SupporterService#unfollow が呼び出し元の userId のみを対象にフォロー解除する")
    @DeleteMapping("/{slug}/follow")
    @Operation(summary = "組織サポーター解除・申請取消（APPROVED/PENDING どちらも取消可）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "解除成功")
    public ResponseEntity<Void> unfollowOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        supporterService.unfollow(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, id);
        return ResponseEntity.noContent().build();
    }

    // SupporterService#getFollowStatus が SecurityUtils.getCurrentUserId() のみを対象ユーザーとして
    // (userId, scopeType, scopeId) 複合キーで自身のフォロー状態のみを引く。
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @SelfScopedEndpoint("SupporterService#getFollowStatus が呼び出し元の userId 自身のフォロー状態のみを返す")
    @GetMapping("/{slug}/follow/status")
    @Operation(summary = "組織サポーター申請状態取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<FollowStatusResponse>> getFollowStatus(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        return ResponseEntity.ok(
                supporterService.getFollowStatus(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, id));
    }

    // ========================================
    // サポーター管理（管理者向け）
    // ========================================

    // 認可根治戦役 Wave3-B1b: 以下 7EP は双子コントローラー TeamController（Wave3-B5 済）と
    // 完全に同型のエンドポイントであり、申請者の個人情報（氏名・メッセージ）や承認/却下操作を扱うため
    // checkAdminOrAbove で保護する（非会員/一般メンバーの無防備アクセスを根治。SupporterService 側は既に
    // applicationId ↔ scope の不一致を SUPPORTER_003 として存在秘匿する実装済み・BOLA対策は温存）。

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @GetMapping("/{slug}/supporters")
    @Operation(summary = "承認済みサポーター一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<SupporterResponse>> getSupporters(
            @PathVariable String slug, Pageable pageable) {
        Long id = organizationService.resolveOrgId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(supporterService.getSupporters(SCOPE_TYPE, id, pageable));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @GetMapping("/{slug}/supporter-applications")
    @Operation(summary = "サポーター申請一覧（status 省略時は全ステータス）",
            description = "status を指定するとその状態の申請だけを返す（管理パネルは PENDING を指定する。CMP-261010-1127）。"
                    + "並びは created_at の新しい順・同時刻は id の大きい順に固定し、sort の指定は使わない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "status が定義されていない値（COMMON_001）")
    public ResponseEntity<PagedResponse<SupporterApplicationResponse>> getSupporterApplications(
            // slug は ScopeSlugIdConverter が直前リテラルから組織の ID へ解決する（G3。Controller で手動解決しない）
            @io.swagger.v3.oas.annotations.Parameter(name = "slug", in = io.swagger.v3.oas.annotations.enums.ParameterIn.PATH,
                    schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string"))
            @PathVariable("slug") Long id,
            @io.swagger.v3.oas.annotations.Parameter(description = "絞り込む状態（PENDING / APPROVED / REJECTED）。省略時は全状態",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            allowableValues = {"PENDING", "APPROVED", "REJECTED"}))
            @RequestParam(name = "status", required = false) String status,
            Pageable pageable) {
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(supporterApplicationListFacade.getApplications(SCOPE_TYPE, id,
                status == null ? null : EnumInputParser.parse(SupporterApplicationStatus.class, status, "status"), pageable));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/{applicationId}/approve")
    @Operation(summary = "サポーター申請を個別承認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "承認成功")
    public ResponseEntity<Void> approveSupporterApplication(
            @PathVariable String slug, @PathVariable Long applicationId) {
        Long id = organizationService.resolveOrgId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        // CMP-261010-1128 §2.3: スコープで絞った (applicationId, userId) の投影を取引の外で 1 回だけ取り、その申請者で運営アカウントを
        // 判定し、同じ投影を承認へ渡す（判定した申請者と処理する申請者を構成上一致させる）。
        ApplicantProjection projection = supporterService.findApplicantProjection(List.of(applicationId), SCOPE_TYPE, id);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(projection.userIds()),
                () -> supporterService.approve(applicationId, SCOPE_TYPE, id, projection));
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/{applicationId}/reject")
    @Operation(summary = "サポーター申請を個別却下")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "却下成功")
    public ResponseEntity<Void> rejectSupporterApplication(
            @PathVariable String slug, @PathVariable Long applicationId) {
        Long id = organizationService.resolveOrgId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        supporterService.reject(applicationId, SCOPE_TYPE, id);
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @PostMapping("/{slug}/supporter-applications/bulk-approve")
    @Operation(summary = "サポーター申請を一括承認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "一括承認成功")
    public ResponseEntity<Void> bulkApproveSupporterApplications(
            @PathVariable String slug, @Valid @RequestBody BulkApproveRequest request) {
        Long id = organizationService.resolveOrgId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        // CMP-261010-1128 §2.3: 個別承認と同じく、投影を 1 回だけ取り、判定と処理に同じ投影を使う。
        ApplicantProjection projection = supporterService.findApplicantProjection(
                request.getApplicationIds(), SCOPE_TYPE, id);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(projection.userIds()),
                () -> supporterService.bulkApprove(request, SCOPE_TYPE, id, projection));
        return ResponseEntity.noContent().build();
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @GetMapping("/{slug}/supporter-settings")
    @Operation(summary = "サポーター設定取得（自動承認ON/OFF）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<SupporterSettingsResponse>> getSupporterSettings(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(ApiResponse.of(supporterService.getSettings(SCOPE_TYPE, id)));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") // 陣 A3-4: サポーター（個人→組織のフォロー）は範囲外
    @PutMapping("/{slug}/supporter-settings")
    @Operation(summary = "サポーター設定更新（自動承認ON/OFF）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<SupporterSettingsResponse>> updateSupporterSettings(
            @PathVariable String slug, @RequestBody UpdateSupporterSettingsRequest request) {
        Long id = organizationService.resolveOrgId(slug);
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
        Long id = organizationService.resolveOrgId(slug);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(inviteService.createInviteToken(id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId()));
    }

    @GetMapping("/{slug}/invite-tokens")
    @Operation(summary = "招待トークン一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<InviteTokenResponse>>> getInviteTokens(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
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
            description = "当該組織の ADMIN/DEPUTY でない")
    public ResponseEntity<ApiResponse<List<PermissionGroupResponse>>> getPermissionGroups(
            @PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 権限グループは組織の権限設計そのものであり、作成/更新/削除
        //（PermissionGroupService 側で checkAdminOrAbove 済み）と同じ粒度で読み取りも保護する。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.ok(ApiResponse.of(
                permissionGroupService.getPermissionGroups(id, SCOPE_TYPE)));
    }

    @PostMapping("/{slug}/permission-groups")
    @Operation(summary = "権限グループ作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> createPermissionGroup(
            @PathVariable String slug, @Valid @RequestBody PermissionGroupRequest req) {
        Long id = organizationService.resolveOrgId(slug);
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
        Long id = organizationService.resolveOrgId(slug);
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
        Long id = organizationService.resolveOrgId(slug);
        return ResponseEntity.ok(ApiResponse.of(
                blockService.getBlocks(id, SCOPE_TYPE, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/{slug}/blocks")
    @Operation(summary = "ユーザーブロック")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "ブロック成功")
    public ResponseEntity<ApiResponse<BlockResponse>> blockUser(
            @PathVariable String slug, @Valid @RequestBody BlockRequest req) {
        Long id = organizationService.resolveOrgId(slug);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(blockService.blockUser(id, SCOPE_TYPE, req, SecurityUtils.getCurrentUserId()));
    }

    @DeleteMapping("/{slug}/blocks/{userId}")
    @Operation(summary = "ユーザーブロック解除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "ブロック解除成功")
    public ResponseEntity<Void> unblockUser(
            @PathVariable String slug, @PathVariable Long userId) {
        Long id = organizationService.resolveOrgId(slug);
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
        Long id = organizationService.resolveOrgId(slug);
        Long userId = SecurityUtils.getCurrentUserId();
        List<String> permissions = roleService.resolveEffectivePermissions(userId, id, SCOPE_TYPE);
        String roleName = accessControlService.getRoleName(userId, id, SCOPE_TYPE);
        boolean scopeAdmin = accessControlService.isAdmin(userId, id, SCOPE_TYPE);
        boolean canGrantAdminOnly = accessControlService.canActAsScopeAdminOnly(userId, id, SCOPE_TYPE);
        boolean canCreateVoteSession = accessControlService.hasAdminOrPermissionInScope(
                userId, id, SCOPE_TYPE, "MANAGE_VOTES");
        boolean scopeAdminOrDeputy = accessControlService.isAdminOrAbove(userId, id, SCOPE_TYPE);
        // CMP-261020-1531: クイック確認の管理可否は送信・宛先プレビューの門と同じ判定
        boolean canManageConfirmable = accessControlService.hasAdminOrPermissionInScope(
                userId, id, SCOPE_TYPE, "SEND_NOTIFICATION");
        return ResponseEntity.ok(ApiResponse.of(
                new EffectivePermissionsResponse(roleName, permissions, scopeAdmin, canGrantAdminOnly,
                        // 予約はチームの機能なので、組織では予約管理の可否を常に false で返す（CMP-261225-0240）
                        canCreateVoteSession, scopeAdminOrDeputy, false,
                        // CMP-261217-1436: 募集管理の可否は門と同じ判定（ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN、かつ在籍中）
                        recruitmentManageAccessGate.canManage(userId, RecruitmentScopeType.ORGANIZATION, id),
                        canManageConfirmable)));
    }

    /**
     * 呼び出し者自身を当該組織から退会させる。
     *
     * <p>認可は {@code RoleService#leaveScope} が担う。同メソッドは
     * {@code (userId, scopeId, scopeType)} の複合キーで {@code user_roles} を引き、
     * 行が無ければ {@code ROLE_001} を送出する＝<b>自分の所属行しか操作できない</b>
     * （認可根治戦役の判定規律「リポジトリ引きの時点で currentUserId と複合キー化」に合致）。
     * 対象ユーザーは常に {@code SecurityUtils.getCurrentUserId()} であり、path から与えられない。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/{slug}/me")
    @Operation(summary = "組織退会")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "退会成功")
    public ResponseEntity<Void> leaveOrganization(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        roleService.leaveScope(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        return ResponseEntity.noContent().build();
    }

    // ========================================
    // 階層表示API (F01.2)
    // ========================================

    /**
     * 対象組織の祖先チェーン（root → 直近の親）を返す。
     *
     * <p>未認証でもアクセス可能（対象組織が PUBLIC の場合）。PRIVATE の場合は未認証で 401・
     * 非メンバー＆非子孫メンバーで 403 を返す。各祖先はその visibility / hierarchyVisibility に応じて
     * フル情報・限定情報・プレースホルダ（{@code hidden: true}）のいずれかとして返す。</p>
     *
     * <p>認可は {@code OrganizationHierarchyService#getAncestors} が担う（requesterId と対象組織の
     * visibility を突き合わせ、PRIVATE なら未認証 401 / 非メンバー かつ 非子孫メンバー 403）。
     * 「子孫組織のメンバーにも祖先チェーンを見せる」判定は {@code ContentVisibilityChecker} の
     * ラダーでは表現できないため、白名簿クラスへ寄せずに Service 側で判定している。</p>
     */
    @AuthorizedInService
    @GetMapping("/{slug}/ancestors")
    @Operation(summary = "祖先組織一覧（階層パンくず用）",
            description = "対象組織の上位組織チェーンを root から直近の親の順に返す。" +
                    "max-depth (default 5) を超える場合は途中で打ち切り、meta.truncated=true を立てる。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401",
            description = "未認証（対象組織が PRIVATE の場合のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "PRIVATE 組織で呼び出し者が直接所属でも子孫メンバーでもない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "対象組織が存在しない / 論理削除済み")
    public ResponseEntity<AncestorsResponse> getAncestors(@PathVariable String slug) {
        Long id = organizationService.resolveOrgId(slug);
        Long requesterId = SecurityUtils.getCurrentUserIdOrNull();
        return ResponseEntity.ok(organizationService.getAncestors(id, requesterId));
    }

    /**
     * 対象組織の直近の子組織一覧を返す（深い孫は含まない）。
     *
     * <p>認可は {@code OrganizationHierarchyService#getChildren} が担う（未認証は 401、
     * PRIVATE 組織は直接所属メンバー以外 403。さらに PRIVATE な子組織は呼び出し者が
     * その子組織のメンバーである場合のみ結果に含める＝行単位フィルタ）。
     * 行単位フィルタは {@code ContentVisibilityChecker} の単一 assert では表現できない。</p>
     */
    @AuthorizedInService
    @GetMapping("/{slug}/children")
    @Operation(summary = "直近の子組織一覧",
            description = "parent_organization_id = id かつ未削除の子組織のみ返す。" +
                    "PRIVATE 子組織は呼び出し者が直接所属メンバーの場合のみ含める。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未認証")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "対象組織が PRIVATE で呼び出し者が直接所属メンバーでない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "対象組織が存在しない / 論理削除済み")
    public ResponseEntity<ChildrenResponse> getChildren(
            @PathVariable String slug,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int size) {
        Long id = organizationService.resolveOrgId(slug);
        Long requesterId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(organizationService.getChildren(id, requesterId, cursor, size));
    }

    // ========================================
    // 組織所属チーム一覧
    // ========================================

    @GetMapping("/{slug}/teams")
    @Operation(summary = "組織所属チーム一覧",
            description = "各チームに所属チームグループ（teamGroup）を付ける。グループ機能が off・未分類・削除済みグループ・"
                    + "閲覧者が組織の MEMBER 以上でない場合は null。teamGroupId（UUID）または unassigned=true で絞り込める（併用は 400。"
                    + "絞り込みは組織の MEMBER 以上と SYSTEM_ADMIN のみ）。他組織・削除済み・不在の teamGroupId は空の一覧を返す。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "teamGroupId と unassigned の併用 / teamGroupId が UUID でない")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "可視性レベル未満（非メンバー等）でアクセス不可 / 非メンバーによるグループ絞り込み")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "組織が存在しない / 論理削除済み")
    public ResponseEntity<ApiResponse<List<OrgTeamSummaryResponse>>> getTeams(
            @PathVariable String slug,
            @RequestParam(required = false) UUID teamGroupId,
            @RequestParam(defaultValue = "false") boolean unassigned) {
        Long id = organizationService.resolveOrgId(slug);
        // F00 正準: 組織の配下構成（所属チーム）は組織本体・メンバー一覧と同じ visibility ラダーで保護する
        //（兄弟 EP getOrganization / getMembers と同じ流儀）。
        Long requesterId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, id, requesterId);
        // F01.2.1 §3.1: チームグループ名の閲覧は組織の MEMBER 以上と SYSTEM_ADMIN のみ（他組織・非メンバーには出さない）
        boolean viewerSeesGroups = requesterId != null
                && (accessControlService.isSystemAdmin(requesterId)
                        || accessControlService.hasRoleOrAbove(requesterId, id, SCOPE_TYPE, "MEMBER"));
        if (teamGroupId != null && unassigned) {
            throw new BusinessException(CommonErrorCode.COMMON_001, List.of(new ErrorResponse.FieldError(
                    "unassigned", "teamGroupId と unassigned は同時に指定できません")));
        }
        if ((teamGroupId != null || unassigned) && !viewerSeesGroups) {
            // グループによる絞り込みは、結果の差からグループ名・所属を推測できてしまうため、グループを見られる人に限る
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return ResponseEntity.ok(ApiResponse.of(
                orgTeamListService.list(id, viewerSeesGroups, teamGroupId, unassigned)));
    }

    // ========================================
    // 組織配下全メンバー一覧
    // ========================================

    @GetMapping("/{slug}/members/all")
    @Operation(summary = "組織配下全メンバー一覧（カスケード通知用・ADMIN/DEPUTY のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "当該組織の ADMIN/DEPUTY でない")
    public ResponseEntity<CursorPagedResponse<OrgAllMembersResponse>> getAllMembers(
            @PathVariable String slug,
            @RequestParam(defaultValue = "INDIVIDUAL") String scope,
            @RequestParam(defaultValue = "50") int size) {
        Long id = organizationService.resolveOrgId(slug);
        // 本 EP は「カスケード通知の宛先選択」という管理者機能のための名簿取得であり、
        // 配下チームまで含めた全メンバーを横断で返す。可視性ラダー（getMembers）より広い母集団を
        // 扱うため、供給先の運用主体である ADMIN/DEPUTY 相当に限定する。
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), id, SCOPE_TYPE);
        List<OrgAllMembersResponse> members = organizationService.getAllMembers(id, scope);
        var meta = new CursorPagedResponse.CursorMeta(null, false, size);
        return ResponseEntity.ok(CursorPagedResponse.of(members, meta));
    }

    // ========================================
    // 組織の復元（SYSTEM_ADMIN専用）
    // ========================================

    @PatchMapping("/{slug}/restore")
    @Operation(summary = "組織復元（SYSTEM_ADMINのみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "復元成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "SYSTEM_ADMIN でない（当該組織の ADMIN であっても不可）")
    public ResponseEntity<Void> restoreOrganization(@PathVariable String slug) {
        // 本 EP は SYSTEM_ADMIN 専用（Service 側 Javadoc・@Operation の宣言どおり）。
        // 組織 ADMIN に開放すると自組織を任意に復活させられるため checkAdminOrAbove では緩すぎる。
        accessControlService.checkSystemAdmin(SecurityUtils.getCurrentUserId());
        Long id = organizationService.resolveOrgIdForRestore(slug);
        organizationRestoreService.restoreOrganization(id);
        return ResponseEntity.noContent().build();
    }
}
