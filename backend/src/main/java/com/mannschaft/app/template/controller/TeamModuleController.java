package com.mannschaft.app.template.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.config.TeamScopeId;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.template.dto.TeamModuleCatalogResponse;
import com.mannschaft.app.template.dto.TeamModuleResponse;
import com.mannschaft.app.template.dto.ToggleModuleRequest;
import com.mannschaft.app.template.service.ModuleScopeView;
import com.mannschaft.app.template.service.ModuleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チームモジュール管理コントローラー。チーム単位のモジュール有効化・テンプレート適用を提供する。
 *
 * <p>先行リリースの閉鎖（陣 A4-7 T1）: 一覧・カタログは閉鎖中に範囲外を除く（{@link ModuleScopeView}。キャッシュの外で絞る）。
 * 切替とテンプレート適用は ADMIN 限定で、在籍も確かめる（在籍を失ってロールだけが残った元管理者を通さない。裁可 Q6 (a)）。
 * 評価の順序: スコープの実在 → ADMIN（403）→ 在籍（403）→ パスと本文の ID の一致（400）→ モジュールの実在 → 閉鎖（403）
 * → レベル・有料・上限（陣立て書 §2-2-4）。</p>
 */
@RestController
@RequestMapping("/api/v1/teams/{slug}/modules")
@Tag(name = "チームモジュール管理")
@RequiredArgsConstructor
public class TeamModuleController {

    private final ModuleService moduleService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final TeamService teamService;
    private final ModuleScopeView moduleScopeView;


    /**
     * チームの有効モジュール一覧を取得する。
     * 在籍中のユーザーが参照できる（在籍中の SUPPORTER を含む。未加入は 403。非公開チームは正式メンバー以上に限り、SUPPORTER も 403）。
     *
     * @param slug チームスラッグ（URL識別子）
     */
    @GetMapping
    @Operation(summary = "チームモジュール一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TeamModuleResponse>>> getTeamModules(
            @PathVariable("slug") TeamScopeId scopeId) {
        Long teamId = scopeId.value();
        teamService.assertActiveTeamExists(teamId);
        // 在籍を共通の門で確認する（CMP-261124-0159。非公開チームは正式メンバー以上。在籍サポーター等は部外者と同一の 403）
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), teamId, "TEAM");
        return ResponseEntity.ok(ApiResponse.of(moduleScopeView.teamModules(moduleService.getTeamModules(teamId))));
    }

    /**
     * チーム機能設定タブ向けの「利用可能 OPTIONAL モジュールのカタログ＋有効状態」を取得する。
     * 在籍中のユーザーが参照できる（在籍中の SUPPORTER を含む。未加入は 403。非公開チームは正式メンバー以上に限り、SUPPORTER も 403）。
     *
     * @param slug チームスラッグ（URL識別子）
     * @return カタログ＋有効状態レスポンス
     */
    @GetMapping("/catalog")
    @Operation(summary = "チーム機能カタログ＋有効状態取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TeamModuleCatalogResponse>> getTeamModuleCatalog(
            @PathVariable("slug") TeamScopeId scopeId) {
        Long teamId = scopeId.value();
        teamService.assertActiveTeamExists(teamId);
        // 在籍を共通の門で確認する（CMP-261124-0159。非公開チームは正式メンバー以上。在籍サポーター等は部外者と同一の 403）
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), teamId, "TEAM");
        return ResponseEntity.ok(ApiResponse.of(moduleScopeView.teamCatalog(moduleService.getTeamModuleCatalog(teamId))));
    }

    /**
     * チームのモジュール有効/無効を切り替える。
     * ADMINのみ実行可能（DEPUTY_ADMIN以下は403）。
     *
     * @param slug チームスラッグ（URL識別子）
     */
    @PatchMapping("/{moduleId}/toggle")
    @Operation(summary = "モジュール有効/無効切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<Void> toggleTeamModule(
            @PathVariable("slug") TeamScopeId scopeId,
            @PathVariable Long moduleId,
            @Valid @RequestBody ToggleModuleRequest request) {
        Long teamId = scopeId.value();
        teamService.assertActiveTeamExists(teamId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // ADMINのみ許可（手本: OrganizationModuleController#toggleOrganizationModule）
        if (!accessControlService.isAdmin(currentUserId, teamId, "TEAM")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // 在籍を確かめる（isAdmin は user_roles しか見ない。陣 A4-7 T1・裁可 Q6 (a)）
        scopeContentAccessGate.checkMembershipForWrite(currentUserId, teamId, "TEAM");
        // パスと本文の moduleId は一致させる（実際の更新対象は本文。食い違いは 400）
        if (!moduleId.equals(request.getModuleId())) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        moduleService.toggleTeamModule(teamId, request, currentUserId);
        return ResponseEntity.ok().build();
    }

    /**
     * テンプレートの推奨モジュールをチームに自動適用する。
     * ADMINのみ実行可能（DEPUTY_ADMIN以下は403）。
     *
     * @param slug チームスラッグ（URL識別子）
     */
    @PutMapping("/template")
    @Operation(summary = "テンプレート適用")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "適用成功")
    public ResponseEntity<Void> applyTemplate(
            @PathVariable("slug") TeamScopeId scopeId,
            @RequestParam Long templateId) {
        Long teamId = scopeId.value();
        teamService.assertActiveTeamExists(teamId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // ADMINのみ許可（テンプレート一括適用はチーム全体のモジュール設定を書き換えるため）
        if (!accessControlService.isAdmin(currentUserId, teamId, "TEAM")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // 在籍を確かめる（陣 A4-7 T1・裁可 Q6 (a)）
        scopeContentAccessGate.checkMembershipForWrite(currentUserId, teamId, "TEAM");
        moduleService.applyTemplate(teamId, templateId, currentUserId);
        return ResponseEntity.ok().build();
    }
}
