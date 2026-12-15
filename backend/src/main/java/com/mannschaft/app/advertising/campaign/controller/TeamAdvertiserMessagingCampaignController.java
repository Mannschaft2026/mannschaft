package com.mannschaft.app.advertising.campaign.controller;

import com.mannschaft.app.advertising.campaign.dto.AudienceConfigRequest;
import com.mannschaft.app.advertising.campaign.dto.AudienceSegmentResponse;
import com.mannschaft.app.advertising.campaign.dto.CampaignChannelRequest;
import com.mannschaft.app.advertising.campaign.dto.CampaignChannelResponse;
import com.mannschaft.app.advertising.campaign.dto.CampaignDetailResponse;
import com.mannschaft.app.advertising.campaign.dto.CampaignListItemResponse;
import com.mannschaft.app.advertising.campaign.dto.CreateCampaignRequest;
import com.mannschaft.app.advertising.campaign.dto.EstimatedReachRangeResponse;
import com.mannschaft.app.advertising.campaign.dto.UpdateCampaignRequest;
import com.mannschaft.app.advertising.campaign.enums.AdCampaignStatus;
import com.mannschaft.app.advertising.campaign.service.AdMessagingCampaignService;
import com.mannschaft.app.advertising.dto.AdvertiserAccountResponse;
import com.mannschaft.app.advertising.service.AdvertiserAccountService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * F09.17 Phase 11-d-2 チームスコープ メッセージ型キャンペーン API。
 *
 * <p>基底パス {@code /api/v1/teams/{teamId}/advertiser/campaigns/messaging}。
 * チームが独立した広告主アカウントを持つ場合の DRAFT CRUD・チャネル設定・ターゲティング設定を提供する。</p>
 *
 * <p>テナント越境制御は {@link AccessControlService#checkAdminOrAbove(Long, Long, String)} で
 * 指定チームの ADMIN 以上を要求し、Service 層の scope_type/scope_id フィルタで 2 段防御する。</p>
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
@RequestMapping("/api/v1/teams/{teamId}/advertiser/campaigns/messaging")
@RequiredArgsConstructor
public class TeamAdvertiserMessagingCampaignController {

    private final AdMessagingCampaignService campaignService;
    private final AdvertiserAccountService advertiserAccountService;
    private final AccessControlService accessControlService;

    /**
     * チームスコープの権限検証。指定チームの ADMIN 以上であることを確認する。
     */
    private void verifyTeamAccess(Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, ScopeType.TEAM.name());
    }

    // ─────────────────────────────────────────────
    // 一覧 / 詳細
    // ─────────────────────────────────────────────

    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping
    public PagedResponse<CampaignListItemResponse> list(
            @PathVariable Long teamId,
            @RequestParam(required = false) AdCampaignStatus status,
            Pageable pageable) {
        verifyTeamAccess(teamId);
        Page<CampaignListItemResponse> page =
                campaignService.listCampaigns(ScopeType.TEAM, teamId, status, pageable);
        List<CampaignListItemResponse> filtered = page.getContent().stream()
                .filter(item -> item != null)
                .toList();
        return PagedResponse.of(
                filtered,
                new PagedResponse.PageMeta(
                        page.getTotalElements(),
                        page.getNumber(),
                        page.getSize(),
                        page.getTotalPages()
                )
        );
    }

    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping("/{id}")
    public ApiResponse<CampaignDetailResponse> get(
            @PathVariable Long teamId,
            @PathVariable UUID id) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.getCampaign(id, ScopeType.TEAM, teamId));
    }

    // ─────────────────────────────────────────────
    // 作成 / 編集 / 削除
    // ─────────────────────────────────────────────

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CampaignDetailResponse> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateCampaignRequest request) {
        verifyTeamAccess(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        AdvertiserAccountResponse account =
                advertiserAccountService.getByScope(ScopeType.TEAM, teamId);
        return ApiResponse.of(campaignService.createCampaign(
                ScopeType.TEAM, teamId, account.id(), userId, request));
    }

    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PutMapping("/{id}")
    public ApiResponse<CampaignDetailResponse> update(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @Valid @RequestBody UpdateCampaignRequest request) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.updateCampaign(
                id, ScopeType.TEAM, teamId, request));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @PathVariable Long teamId,
            @PathVariable UUID id) {
        verifyTeamAccess(teamId);
        campaignService.softDeleteCampaign(id, ScopeType.TEAM, teamId);
    }

    // ─────────────────────────────────────────────
    // チャネル CRUD
    // ─────────────────────────────────────────────

    @PostMapping("/{id}/channels")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CampaignChannelResponse> addChannel(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @Valid @RequestBody CampaignChannelRequest request) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.addChannel(
                id, ScopeType.TEAM, teamId, request));
    }

    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PutMapping("/{id}/channels/{channelId}")
    public ApiResponse<CampaignChannelResponse> updateChannel(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @PathVariable UUID channelId,
            @Valid @RequestBody CampaignChannelRequest request) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.updateChannel(
                channelId, ScopeType.TEAM, teamId, request));
    }

    @DeleteMapping("/{id}/channels/{channelId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeChannel(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @PathVariable UUID channelId) {
        verifyTeamAccess(teamId);
        campaignService.removeChannel(channelId, ScopeType.TEAM, teamId);
    }

    // ─────────────────────────────────────────────
    // ターゲティング設定
    // ─────────────────────────────────────────────

    @PostMapping("/{id}/audience")
    public ApiResponse<List<AudienceSegmentResponse>> setAudience(
            @PathVariable Long teamId,
            @PathVariable UUID id,
            @Valid @RequestBody AudienceConfigRequest request) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.setAudience(
                id, ScopeType.TEAM, teamId, request));
    }

    /**
     * F09.19.7 §10.2 / AC-7.2: 推定リーチのレンジを返す（ウィザード Step4 用）。
     */
    @PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @PostMapping("/{id}/preview")
    public ApiResponse<EstimatedReachRangeResponse> preview(
            @PathVariable Long teamId,
            @PathVariable UUID id) {
        verifyTeamAccess(teamId);
        return ApiResponse.of(campaignService.preview(id, ScopeType.TEAM, teamId));
    }
}
