package com.mannschaft.app.admin.controller;

import com.mannschaft.app.admin.dto.AdminBusinessAlertSummaryResponse;
import com.mannschaft.app.admin.service.AdminBusinessAlertService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * 業務アラートコントローラー（F10.7）。
 *
 * <p>認証済み ADMIN/DEPUTY_ADMIN ユーザーが管理するチームの予約・問い合わせ未読件数のサマリーを返す。</p>
 *
 * <p>設計書: docs/features/F10.7_admin_business_alert.md §4</p>
 */
@RestController
@RequestMapping("/api/v1/admin/business-alerts")
@Tag(name = "管理 - 業務アラート", description = "F10.7 業務アラートAPI（チーム/組織管理者向け）")
@RequiredArgsConstructor
public class AdminBusinessAlertController {

    private final AdminBusinessAlertService adminBusinessAlertService;
    /** CMP-261124-0159 PR-ALIC-BE: 非公開チームの親チーム上限（在籍の無いロールだけのチームを外す）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 業務アラートサマリーを取得する。
     *
     * <p>認証済みユーザーが管理するチームごとの新規予約・承認待ち・問い合わせ未読件数を返す。
     * Valkey に 60 秒間キャッシュする。</p>
     *
     * @return 業務アラートサマリー
     */
    @GetMapping("/summary")
    @Operation(
            summary = "業務アラートサマリー取得",
            description = "認証済み ADMIN/DEPUTY_ADMIN ユーザーが管理するチームの予約・問い合わせ件数サマリーを返す。" +
                    "少なくとも 1 チームで ADMIN/DEPUTY_ADMIN ロールを持たない場合は 403。")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未認証"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "ADMIN/DEPUTY_ADMIN ロールなし"),
    })
    @PreAuthorize("@adminRoleChecker.hasAnyAdminRoleInAnyTeam(authentication)")
    public ResponseEntity<ApiResponse<AdminBusinessAlertSummaryResponse>> getSummary() {
        Long userId = SecurityUtils.getCurrentUserId();
        AdminBusinessAlertSummaryResponse response = withinTeamContentCap(userId,
                adminBusinessAlertService.getSummary(userId));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 親チーム上限を越えるチームを外す（CMP-261124-0159 PR-ALIC-BE。F00 §20.2 規則 9）。
     *
     * <p>サマリーの母集団（{@code user_roles} の ADMIN / DEPUTY_ADMIN のチーム）は在籍を保証しないため、非公開チームで在籍を
     * 失ってロールだけが残った元管理者にもチーム名・件数を返していた。キャッシュ（60 秒）の後でも毎回効くよう、応答を返す直前に
     * 一括で 1 回判定して外す（区分 (b)。docs/security/03 §3.6 により SYSTEM_ADMIN も免除しない）。外した結果、管理するチームが
     * 1 件も残らなければ、{@code @PreAuthorize} で拒否される部外者と同じ応答（403）にする。合計件数は残ったチームで数え直す。</p>
     */
    private AdminBusinessAlertSummaryResponse withinTeamContentCap(Long userId, AdminBusinessAlertSummaryResponse summary) {
        if (summary == null || summary.getData() == null || summary.getData().getTeams() == null
                || summary.getData().getTeams().isEmpty()) {
            return summary;
        }
        List<AdminBusinessAlertSummaryResponse.TeamAlert> teams = summary.getData().getTeams();
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId,
                teams.stream().map(AdminBusinessAlertSummaryResponse.TeamAlert::getTeamId).toList());
        if (beyond.isEmpty()) {
            return summary;
        }
        List<AdminBusinessAlertSummaryResponse.TeamAlert> kept = teams.stream()
                .filter(team -> !beyond.contains(team.getTeamId())).toList();
        if (kept.isEmpty()) {
            throw new AccessDeniedException("管理するチームがありません");
        }
        int totalPending = 0;
        for (AdminBusinessAlertSummaryResponse.TeamAlert team : kept) {
            AdminBusinessAlertSummaryResponse.Alerts alerts = team.getAlerts();
            if (alerts != null) {
                totalPending += alerts.getNewReservations() + alerts.getPendingApproval() + alerts.getUnreadInquiries();
            }
        }
        return AdminBusinessAlertSummaryResponse.builder()
                .data(AdminBusinessAlertSummaryResponse.Data.builder().teams(kept).totalPending(totalPending).build())
                .build();
    }
}
