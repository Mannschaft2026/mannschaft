package com.mannschaft.app.onboarding.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.onboarding.OnboardingProgressStatus;
import com.mannschaft.app.onboarding.dto.OnboardingProgressResponse;
import com.mannschaft.app.onboarding.dto.RemindResponse;
import com.mannschaft.app.onboarding.service.OnboardingProgressService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * チームスコープのオンボーディング進捗管理コントローラー（ADMIN用）。
 * <p>
 * チーム管理者がメンバーのオンボーディング進捗を一覧取得し、リマインドを送信するためのエンドポイントを提供する。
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
@RequestMapping("/api/v1/teams/{teamId}/onboarding")
@RequiredArgsConstructor
public class TeamOnboardingProgressController {

    private final OnboardingProgressService onboardingProgressService;
    private final AccessControlService accessControlService;

    /**
     * チームスコープの進捗一覧を取得する。
     */
    @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")
    @GetMapping("/progresses")
    public PagedResponse<OnboardingProgressResponse> list(
            @PathVariable Long teamId,
            @RequestParam(required = false) OnboardingProgressStatus status,
            Pageable pageable) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        Page<OnboardingProgressResponse> page =
                onboardingProgressService.listByScope("TEAM", teamId, status, pageable);
        return PagedResponse.of(
                page.getContent(),
                new PagedResponse.PageMeta(
                        page.getTotalElements(),
                        page.getNumber(),
                        page.getSize(),
                        page.getTotalPages()
                )
        );
    }

    /**
     * チームスコープのメンバーにリマインドを送信��る。
     */
    @PostMapping("/remind")
    public ApiResponse<RemindResponse> sendReminders(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        return ApiResponse.of(onboardingProgressService.sendReminders("TEAM", teamId));
    }
}
