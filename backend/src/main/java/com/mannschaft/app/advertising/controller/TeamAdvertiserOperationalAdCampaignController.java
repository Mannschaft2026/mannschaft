package com.mannschaft.app.advertising.controller;

import com.mannschaft.app.advertising.AdvertiserAccountStatus;
import com.mannschaft.app.advertising.dto.CreateOperationalCampaignRequest;
import com.mannschaft.app.advertising.dto.OperationalCampaignResponse;
import com.mannschaft.app.advertising.entity.AdCampaignEntity.CampaignStatus;
import com.mannschaft.app.advertising.entity.AdvertiserAccountEntity;
import com.mannschaft.app.advertising.repository.AdvertiserAccountRepository;
import com.mannschaft.app.advertising.service.OperationalAdCampaignService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 運用型キャンペーン CRUD（チーム広告主向け。F09.19 §6.5 / §16 F09.19.5 AC-5.1）。
 *
 * <p>組織版 {@link OrganizationOperationalAdCampaignController} と対称で、scope を TEAM に固定する。
 * 認可は {@code AccessControlService.checkAdminOrAbove}（当該チーム ADMIN 以上）+ 当該チームの
 * 広告主アカウント（ACTIVE・未削除）の存在検証。他チームの ADMIN は越境として 403（COMMON_002）。
 * ad_campaigns は F09.19.5 で advertiser_account_id 直結に scope 化済みのため、チームでも構造的に
 * キャンペーンを保持できる。</p>
 *
 * <p>CMP-261124-0159 PR-Z2: 読み取り（GET）には {@code @PreAuthorize("@accessGuard.isScopeAdmin(...)")} で親チーム上限を重ねる。
 * {@code checkAdminOrAbove} は {@code user_roles} のロールだけで判定するため、非公開チーム（{@code MEMBERS_AND_ABOVE}）の
 * 在籍を失ってロールだけ残った元管理者も通していた。{@code AccessGuard#isScopeAdmin} は読み取りの要求で上限
 * （{@code ScopeContentAccessGate#isBeyondTeamContentCapUnlessSystemAdmin}。閲覧者本人の読み取りなので SYSTEM_ADMIN は区分 (a) で免除）を
 * AND し、拒否は部外者と同一の 403（COMMON_002）。従来の {@code checkAdminOrAbove} はそのまま残す（SYSTEM_ADMIN・公開チームの結果は不変）。
 * 既存データを応答で返す書き込み（中身を返す書き込み。F00 §20.5.1。HTTP メソッドではなく応答の中身で分類する）には
 * {@code @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(...)")} で同じ上限を重ねる（書き込みの要求では区分 (a) の
 * 免除が効かないため、SYSTEM_ADMIN を従来どおり通す同メソッドを使う）。新規作成・削除など既存データを返さない書き込みは従来どおり。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/advertiser/ad-campaigns")
@RequiredArgsConstructor
public class TeamAdvertiserOperationalAdCampaignController {

    private final OperationalAdCampaignService operationalAdCampaignService;
    private final AccessControlService accessControlService;
    private final AdvertiserAccountRepository advertiserAccountRepository;

    /**
     * ADMIN 以上かつ当該チームに ACTIVE な広告主アカウントが存在することを検証する。
     * いずれかを満たさなければ 403（存在有無を問わず）。
     */
    private void verifyAdvertiserAccess(Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, ScopeType.TEAM.name());
        AdvertiserAccountEntity account = advertiserAccountRepository
                .findByScopeTypeAndScopeIdAndDeletedAtIsNull(ScopeType.TEAM, teamId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
        if (account.getStatus() != AdvertiserAccountStatus.ACTIVE) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** 作成（DRAFT）。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OperationalCampaignResponse> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateOperationalCampaignRequest request) {
        verifyAdvertiserAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(operationalAdCampaignService.create(
                ScopeType.TEAM, teamId, userId, request));
    }

    /** 一覧（status フィルタ・ページング・created_at DESC）。 */
    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping
    public PagedResponse<OperationalCampaignResponse> list(
            @PathVariable Long teamId,
            @RequestParam(required = false) CampaignStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        verifyAdvertiserAccess(teamId);
        return operationalAdCampaignService.list(ScopeType.TEAM, teamId, status, page, size);
    }

    /** 詳細。 */
    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping("/{campaignId}")
    public ApiResponse<OperationalCampaignResponse> get(
            @PathVariable Long teamId,
            @PathVariable Long campaignId) {
        verifyAdvertiserAccess(teamId);
        return ApiResponse.of(operationalAdCampaignService.get(
                ScopeType.TEAM, teamId, campaignId));
    }

    /** 編集（DRAFT / PAUSED のみ。POST と同形の全フィールド送信）。 */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PutMapping("/{campaignId}")
    public ApiResponse<OperationalCampaignResponse> update(
            @PathVariable Long teamId,
            @PathVariable Long campaignId,
            @Valid @RequestBody CreateOperationalCampaignRequest request) {
        verifyAdvertiserAccess(teamId);
        return ApiResponse.of(operationalAdCampaignService.update(
                ScopeType.TEAM, teamId, campaignId, request));
    }

    /** DRAFT → PENDING_REVIEW。 */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PostMapping("/{campaignId}/submit")
    public ApiResponse<OperationalCampaignResponse> submit(
            @PathVariable Long teamId,
            @PathVariable Long campaignId) {
        verifyAdvertiserAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(operationalAdCampaignService.submit(
                ScopeType.TEAM, teamId, campaignId, userId));
    }

    /** ACTIVE → PAUSED。 */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PostMapping("/{campaignId}/pause")
    public ApiResponse<OperationalCampaignResponse> pause(
            @PathVariable Long teamId,
            @PathVariable Long campaignId) {
        verifyAdvertiserAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(operationalAdCampaignService.pause(
                ScopeType.TEAM, teamId, campaignId, userId));
    }

    /** PAUSED → ACTIVE。 */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PostMapping("/{campaignId}/resume")
    public ApiResponse<OperationalCampaignResponse> resume(
            @PathVariable Long teamId,
            @PathVariable Long campaignId) {
        verifyAdvertiserAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(operationalAdCampaignService.resume(
                ScopeType.TEAM, teamId, campaignId, userId));
    }

    /** ACTIVE / PAUSED → ENDED（終端・不可逆）。 */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PostMapping("/{campaignId}/end")
    public ApiResponse<OperationalCampaignResponse> end(
            @PathVariable Long teamId,
            @PathVariable Long campaignId) {
        verifyAdvertiserAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(operationalAdCampaignService.end(
                ScopeType.TEAM, teamId, campaignId, userId));
    }
}
