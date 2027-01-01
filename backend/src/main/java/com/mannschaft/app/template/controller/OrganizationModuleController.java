package com.mannschaft.app.template.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.config.OrgScopeId;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.template.dto.OrgModuleCatalogResponse;
import com.mannschaft.app.template.dto.OrgModuleResponse;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 組織モジュール管理コントローラー。組織単位のモジュール有効化・一覧取得を提供する。
 * GET: 在籍中のユーザー（SUPPORTER を含む）、PATCH: ADMINのみ許可する。
 *
 * <p>先行リリースの閉鎖（陣 A4-7 T1）: 一覧・カタログは閉鎖中に範囲外を除く（{@link ModuleScopeView}）。切替は ADMIN 限定で
 * 在籍も確かめ、パスと本文の ID の一致を確かめてから Service が閉鎖を判定する（陣立て書 §2-2-4）。</p>
 */
@RestController
@RequestMapping("/api/v1/organizations/{slug}/modules")
@Tag(name = "組織モジュール管理")
@RequiredArgsConstructor
public class OrganizationModuleController {

    private final ModuleService moduleService;
    private final AccessControlService accessControlService;
    private final OrganizationService organizationService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ModuleScopeView moduleScopeView;

    /**
     * 組織の有効モジュール一覧を取得する。
     * 在籍中のユーザーが参照できる（在籍中の SUPPORTER を含む。未加入は 403。公開・非公開で変わらない）。
     *
     * @param slug 組織スラッグ（URL識別子）
     * @return 組織モジュールレスポンスリスト
     */
    @GetMapping
    @Operation(summary = "組織モジュール一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<OrgModuleResponse>>> getOrganizationModules(
            @PathVariable("slug") OrgScopeId scopeId) {
        Long orgId = scopeId.value();
        organizationService.assertActiveOrganizationExists(orgId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 在籍を確認する（isMember は memberships の在籍だけを見る。在籍中の SUPPORTER も通る）
        accessControlService.checkMembership(currentUserId, orgId, "ORGANIZATION");
        return ResponseEntity.ok(ApiResponse.of(
                moduleScopeView.organizationModules(moduleService.getOrganizationModules(orgId))));
    }

    /**
     * 組織機能設定タブ向けの「利用可能 OPTIONAL モジュールのカタログ＋有効状態」を取得する。
     * 在籍中のユーザーが参照できる（在籍中の SUPPORTER を含む。未加入は 403。公開・非公開で変わらない）。
     *
     * @param slug 組織スラッグ（URL識別子）
     * @return カタログ＋有効状態レスポンス
     */
    @GetMapping("/catalog")
    @Operation(summary = "組織機能カタログ＋有効状態取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<OrgModuleCatalogResponse>> getOrganizationModuleCatalog(
            @PathVariable("slug") OrgScopeId scopeId) {
        Long orgId = scopeId.value();
        organizationService.assertActiveOrganizationExists(orgId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 在籍を確認する（在籍中の SUPPORTER も通る。未加入は 403）
        accessControlService.checkMembership(currentUserId, orgId, "ORGANIZATION");
        return ResponseEntity.ok(ApiResponse.of(
                moduleScopeView.organizationCatalog(moduleService.getOrganizationModuleCatalog(orgId))));
    }

    /**
     * 組織のモジュール有効/無効を切り替える。
     * ADMINのみ実行可能（DEPUTY_ADMIN以下は403）。
     *
     * @param slug     組織スラッグ（URL識別子）
     * @param moduleId モジュールID（パスパラメーター、リクエストボディと一致させること）
     * @param request  トグルリクエスト
     * @return 200 OK
     */
    @PatchMapping("/{moduleId}/toggle")
    @Operation(summary = "組織モジュール有効/無効切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<Void> toggleOrganizationModule(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long moduleId,
            @Valid @RequestBody ToggleModuleRequest request) {
        Long orgId = scopeId.value();
        organizationService.assertActiveOrganizationExists(orgId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // ADMINのみ許可
        if (!accessControlService.isAdmin(currentUserId, orgId, "ORGANIZATION")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // 在籍を確かめる（isAdmin は user_roles しか見ない。陣 A4-7 T1・裁可 Q6 (a)）
        scopeContentAccessGate.checkMembershipForWrite(currentUserId, orgId, "ORGANIZATION");
        // パスと本文の moduleId は一致させる（実際の更新対象は本文。食い違いは 400）
        if (!moduleId.equals(request.getModuleId())) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        moduleService.toggleOrganizationModule(orgId, request, currentUserId);
        return ResponseEntity.ok().build();
    }
}
