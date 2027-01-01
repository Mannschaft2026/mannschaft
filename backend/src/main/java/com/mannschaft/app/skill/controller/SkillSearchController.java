package com.mannschaft.app.skill.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.skill.SkillStatus;
import com.mannschaft.app.skill.dto.SkillSearchItemResponse;
import com.mannschaft.app.skill.service.SkillCsvService;
import com.mannschaft.app.skill.service.SkillSearchService;
import com.mannschaft.app.skill.service.SkillViewerAccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * スキル検索・エクスポートコントローラー。
 * チームスコープのスキル検索とCSVエクスポートを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/skills")
@RequiredArgsConstructor
public class SkillSearchController {

    private final SkillSearchService skillSearchService;
    private final SkillCsvService skillCsvService;
    private final SkillViewerAccessGuard skillViewerAccessGuard;

    /**
     * スコープ内のメンバーをスキル条件で検索する。
     * 認可: ADMIN・SYSTEM_ADMIN・MANAGE_MEMBER を持つ DEPUTY_ADMIN（F07.5 §2。CMP-261012-0313）
     */
    @GetMapping("/search")
    public ApiResponse<List<SkillSearchItemResponse>> searchSkills(
            @PathVariable Long teamId,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) SkillStatus status,
            @RequestParam(defaultValue = "false") boolean includeExpired,
            @RequestParam(required = false) String keyword) {
        Long userId = SecurityUtils.getCurrentUserId();
        skillViewerAccessGuard.checkCanViewTeamMemberSkills(userId, teamId);
        return skillSearchService.searchMembers(
                "TEAM", teamId, categoryId, status, includeExpired, keyword);
    }

    /**
     * スコープ内の全資格データをCSVとして非同期エクスポートする。
     * 認可: ADMIN・SYSTEM_ADMIN・MANAGE_MEMBER を持つ DEPUTY_ADMIN（F07.5 §2。CMP-261012-0313）
     */
    @SupportAccessDenied
    @GetMapping("/export")
    public ResponseEntity<ApiResponse<Void>> exportCsv(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        skillViewerAccessGuard.checkCanViewTeamMemberSkills(userId, teamId);
        skillCsvService.exportAsync("TEAM", teamId, userId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.of(null));
    }
}
