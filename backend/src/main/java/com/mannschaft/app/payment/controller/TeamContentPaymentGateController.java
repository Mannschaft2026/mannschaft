package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.payment.dto.ContentGateSetResponse;
import com.mannschaft.app.payment.dto.ContentPaymentGateRequest;
import com.mannschaft.app.payment.dto.ContentPaymentGateResponse;
import com.mannschaft.app.payment.service.ContentPaymentGateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チームコンテンツゲートコントローラー。チーム内コンテンツのアクセスゲート管理を提供する。
 * <p>
 * エンドポイント数: 2（GET, PUT）
 *
 * <p><b>認可根治戦役 Wave6（B3・2026-07-21）:</b> 双子の {@link OrganizationContentPaymentGateController}
 * （Wave5早馬B1b で敷設済み）と同水準へ揃える。閲覧系（GET）は
 * 共通の門 {@link ScopeContentAccessGate#checkScopeContentAccess}（CMP-261124-0159 PR-W4。従来の {@code checkMembership} に
 * 親チーム上限を足したもの）、変更系（PUT）は
 * {@link AccessControlService#checkAdminOrAbove} を "TEAM" スコープで要求する。
 * 変更前の状態に関する詳細はマージ後に戦役台帳へ記録する。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{id}/content-payment-gates")
@Tag(name = "チームコンテンツゲート", description = "F08.2 チームコンテンツアクセスゲート")
@RequiredArgsConstructor
public class TeamContentPaymentGateController {

    private final ContentPaymentGateService contentPaymentGateService;
    private final AccessControlService accessControlService;
    /** 閲覧は親チーム上限（非公開チームの中身は正式メンバーだけ。F00 §20）を含む共通の門を通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;


    /**
     * チーム内のコンテンツゲート一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "チームコンテンツゲート一覧")
    public ResponseEntity<PagedResponse<ContentPaymentGateResponse>> listContentGates(
            @PathVariable Long id,
            @RequestParam(required = false) String contentType,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), id, "TEAM");
        Page<ContentPaymentGateResponse> result = contentPaymentGateService.listTeamContentGates(
                id, contentType, PageRequest.of(page, Math.min(size, 100)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * チーム内のコンテンツゲートを一括設定する。
     */
    @PutMapping
    @Operation(summary = "チームコンテンツゲート一括設定")
    public ResponseEntity<ApiResponse<ContentGateSetResponse>> setContentGates(
            @PathVariable Long id,
            @Valid @RequestBody ContentPaymentGateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, id, "TEAM");
        ContentGateSetResponse response = contentPaymentGateService.setTeamContentGates(
                id, userId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
