package com.mannschaft.app.admin.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.template.dto.ToggleModuleRequest;
import com.mannschaft.app.template.service.ModuleScopeView;
import com.mannschaft.app.template.service.ModuleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チーム・組織管理者向けモジュール管理コントローラー（旧経路。FE からは呼ばれていない）。
 * チームおよび組織スコープのモジュール一覧取得・有効/無効切替を提供する。
 *
 * <p>先行リリースの閉鎖（陣 A4-7 T1・裁可 Q6 (a)）: 一覧は閉鎖中に範囲外を除く。切替は新経路
 * （{@code /teams/{slug}/modules/{moduleId}/toggle}）とそろえ、ADMIN 限定（DEPUTY_ADMIN は 403）＋在籍の確認＋パスと本文の ID の
 * 一致（400）＋閉鎖（範囲外は有効化・無効化とも 403）にする。組織の切替は従来どおり DB を書かない。</p>
 */
@RestController
@Tag(name = "管理 - モジュール", description = "チーム/組織管理者向けモジュール管理API")
@RequiredArgsConstructor
public class AdminModuleController {

    private final ModuleService moduleService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ModuleScopeView moduleScopeView;
    private final TeamService teamService;
    private final OrganizationService organizationService;

    /**
     * チームのモジュール一覧を取得する。
     *
     * @param teamId チームID
     * @return モジュール一覧
     */
    // CMP-261124-0159 PR-Z4: 管理者・権限の判定は user_roles だけを見るため、非公開チームでは在籍を失ってロールだけが残った元管理者を
    // 部外者と同一の 403 にする（isScopeAdminWithinContentCap。SYSTEM_ADMIN は従来の判定どおりで新たな短絡は足さない）。
    // 構築子の署名が凍結されている Service に門を足さずに上限を AND する
    @org.springframework.security.access.prepost.PreAuthorize("@accessGuard.isScopeAdminWithinContentCap(authentication, #teamId, 'TEAM')")
    @GetMapping("/api/v1/teams/{teamId}/admin/modules")
    @Operation(summary = "チームモジュール一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<AdminModuleItem>>> listTeamModules(
            @PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        List<AdminModuleItem> items = moduleScopeView.teamModules(moduleService.getTeamModules(teamId)).stream()
                .map(m -> new AdminModuleItem(
                        String.valueOf(m.getModuleId()),
                        m.getModuleName(),
                        Boolean.TRUE.equals(m.getIsEnabled())))
                .toList();
        return ResponseEntity.ok(ApiResponse.of(items));
    }

    /**
     * チームのモジュール有効/無効を切り替える。
     *
     * @param teamId   チームID
     * @param moduleId モジュールID文字列
     * @param request  有効/無効リクエスト
     */
    @PutMapping("/api/v1/teams/{teamId}/admin/modules/{moduleId}")
    @Operation(summary = "チームモジュール切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<Void> toggleTeamModule(
            @PathVariable Long teamId,
            @PathVariable String moduleId,
            @Valid @RequestBody ToggleModuleRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 評価順（F01.3 §6-1）: スコープの実在（不在・論理削除・非 ACTIVE は 404 TEAM_001）→ ADMIN → 在籍 → moduleId の一致
        teamService.assertActiveTeamExists(teamId);
        requireAdminMember(userId, teamId, "TEAM");
        requireSameModule(moduleId, request);
        moduleService.toggleTeamModule(teamId, request, userId);
        return ResponseEntity.ok().build();
    }

    /**
     * 組織のモジュール一覧を取得する。
     * 組織スコープは現時点ではチームID=0として扱う（TODO: 組織スコープ対応）。
     *
     * @param organizationId 組織ID
     * @return モジュール一覧
     */
    @GetMapping("/api/v1/organizations/{organizationId}/admin/modules")
    @Operation(summary = "組織モジュール一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<AdminModuleItem>>> listOrgModules(
            @PathVariable Long organizationId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, organizationId, "ORGANIZATION");
        List<AdminModuleItem> items = moduleScopeView.moduleCatalog(moduleService.getModuleCatalog()).stream()
                .map(m -> new AdminModuleItem(
                        String.valueOf(m.getId()),
                        m.getName(),
                        m.getIsActive()))
                .toList();
        return ResponseEntity.ok(ApiResponse.of(items));
    }

    /**
     * 組織のモジュール有効/無効を切り替える。
     *
     * @param organizationId 組織ID
     * @param moduleId       モジュールID文字列
     * @param request        有効/無効リクエスト
     */
    @PutMapping("/api/v1/organizations/{organizationId}/admin/modules/{moduleId}")
    @Operation(summary = "組織モジュール切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<Void> toggleOrgModule(
            @PathVariable Long organizationId,
            @PathVariable String moduleId,
            @Valid @RequestBody ToggleModuleRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 評価順（F01.3 §6-1）: スコープの実在（不在・論理削除・非 ACTIVE は 404 ORG_001）→ ADMIN → 在籍 → moduleId の一致。
        // この経路は DB を書かないが、ロールと在籍が残った非アクティブな組織に成功を返さないよう、実在を先に確かめる。
        organizationService.assertActiveOrganizationExists(organizationId);
        requireAdminMember(userId, organizationId, "ORGANIZATION");
        requireSameModule(moduleId, request);
        // モジュールの実在（TMPL_002）と閉鎖（範囲外は 403）は新経路と同じに判定する
        moduleScopeView.requireToggleAllowed(moduleService.getModule(request.getModuleId()).getData().getSlug());
        // 組織スコープのモジュールトグルは将来実装（現時点は受け付けてOKを返す。DB は書かない）
        return ResponseEntity.ok().build();
    }

    /** ADMIN 限定（DEPUTY_ADMIN 以下は 403）で、在籍も確かめる（isAdmin は user_roles しか見ないため）。 */
    private void requireAdminMember(Long userId, Long scopeId, String scopeType) {
        if (!accessControlService.isAdmin(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        scopeContentAccessGate.checkMembershipForWrite(userId, scopeId, scopeType);
    }

    /** パスの moduleId（数値の文字列）と本文の moduleId が一致しなければ 400（実際の更新対象は本文）。 */
    private static void requireSameModule(String pathModuleId, ToggleModuleRequest request) {
        Long parsed;
        try {
            parsed = Long.valueOf(pathModuleId);
        } catch (NumberFormatException e) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        if (!parsed.equals(request.getModuleId())) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    /**
     * 管理者向けモジュール一覧アイテム DTO。
     * フロントエンドの期待する形式 { moduleId, name, enabled } に対応する。
     */
    public record AdminModuleItem(String moduleId, String name, boolean enabled) {}
}
