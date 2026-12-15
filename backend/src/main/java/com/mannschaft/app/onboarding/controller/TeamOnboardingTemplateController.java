package com.mannschaft.app.onboarding.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.onboarding.dto.CreateOnboardingTemplateRequest;
import com.mannschaft.app.onboarding.dto.OnboardingTemplateResponse;
import com.mannschaft.app.onboarding.service.OnboardingTemplateService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チームスコープのオンボーディングテンプレート管理コントローラ��。
 * <p>
 * チーム管理者がチーム固有のオンボーディングテンプレートを作成・一覧取得するためのエンドポイントを提供する。
 *
 * <p>CMP-261124-0159 PR-Z2: 読み取り（GET）には {@code @PreAuthorize("@accessGuard.isScopeAdmin(...)")} で親チーム上限を重ねる。
 * {@code checkAdminOrAbove} は {@code user_roles} のロールだけで判定するため、非公開チーム（{@code MEMBERS_AND_ABOVE}）の
 * 在籍を失ってロールだけ残った元管理者も通していた。{@code AccessGuard#isScopeAdmin} は読み取りの要求で上限
 * （{@code ScopeContentAccessGate#isBeyondTeamContentCapUnlessSystemAdmin}。閲覧者本人の読み取りなので SYSTEM_ADMIN は区分 (a) で免除）を
 * AND し、拒否は部外者と同一の 403（COMMON_002）。従来の {@code checkAdminOrAbove} はそのまま残す（SYSTEM_ADMIN・公開チームの結果は不変）。
 * 書き込みは対象外（従来どおり）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/onboarding/templates")
@RequiredArgsConstructor
public class TeamOnboardingTemplateController {

    private final OnboardingTemplateService onboardingTemplateService;
    private final AccessControlService accessControlService;

    /**
     * チームスコープのテンプレート一覧を取得する。
     */
    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping
    public ApiResponse<List<OnboardingTemplateResponse>> list(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        return ApiResponse.of(onboardingTemplateService.listByScope("TEAM", teamId));
    }

    /**
     * チームスコープのテンプレートを新規作成する。
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OnboardingTemplateResponse> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateOnboardingTemplateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        return ApiResponse.of(onboardingTemplateService.create("TEAM", teamId, userId, request));
    }
}
