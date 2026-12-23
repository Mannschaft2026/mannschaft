package com.mannschaft.app.cms.controller;

import com.mannschaft.app.cms.dto.BlogScopeSettingsResponse;
import com.mannschaft.app.cms.dto.UpdateBlogScopeSettingsRequest;
import com.mannschaft.app.cms.service.BlogScopeSettingsAccessGuard;
import com.mannschaft.app.cms.service.BlogScopeSettingsService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * チーム／組織のブログ設定（掲載申請の承認不要設定）API（CMP-261207-0833。仕様 F06.1）。
 *
 * <p>認可は各メソッドで先に {@link BlogScopeSettingsAccessGuard#requireScopeManager}（スコープ ADMIN、または
 * {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN。所属者で権限不足は 403、部外者・不存在は 404）を通す。
 * パス変数 {@code teamId} / {@code orgId} は数値 ID と slug の両方を受け付ける（{@code ScopeSlugIdConverter}）。</p>
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "ブログ設定（チーム・組織）", description = "F06.1 掲載申請の承認不要設定")
@RequiredArgsConstructor
public class BlogScopeSettingsController {

    private final BlogScopeSettingsAccessGuard accessGuard;
    private final BlogScopeSettingsService settingsService;

    /** チームのブログ設定を取得する。 */
    @GetMapping("/teams/{teamId}/blog/settings")
    @Operation(summary = "チームのブログ設定取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<BlogScopeSettingsResponse>> getTeamBlogSettings(@PathVariable Long teamId) {
        // CMP-261124-0159 PR-ALIC-BE: 読み取りは親チーム上限を AND（ロールだけ残った元管理者は部外者と同じ 404）
        accessGuard.requireScopeManagerForRead(true, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(settingsService.get(true, teamId)));
    }

    /** チームのブログ設定を更新する。 */
    @PutMapping("/teams/{teamId}/blog/settings")
    @Operation(summary = "チームのブログ設定更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<BlogScopeSettingsResponse>> updateTeamBlogSettings(
            @PathVariable Long teamId, @Valid @RequestBody UpdateBlogScopeSettingsRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessGuard.requireScopeManager(true, teamId, userId);
        return ResponseEntity.ok(ApiResponse.of(settingsService.update(true, teamId, userId, request)));
    }

    /** 組織のブログ設定を取得する。 */
    @GetMapping("/organizations/{orgId}/blog/settings")
    @Operation(summary = "組織のブログ設定取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<BlogScopeSettingsResponse>> getOrganizationBlogSettings(@PathVariable Long orgId) {
        accessGuard.requireScopeManager(false, orgId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(settingsService.get(false, orgId)));
    }

    /** 組織のブログ設定を更新する。 */
    @PutMapping("/organizations/{orgId}/blog/settings")
    @Operation(summary = "組織のブログ設定更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<BlogScopeSettingsResponse>> updateOrganizationBlogSettings(
            @PathVariable Long orgId, @Valid @RequestBody UpdateBlogScopeSettingsRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessGuard.requireScopeManager(false, orgId, userId);
        return ResponseEntity.ok(ApiResponse.of(settingsService.update(false, orgId, userId, request)));
    }
}
