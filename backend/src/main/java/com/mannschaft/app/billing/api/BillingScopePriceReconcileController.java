package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileHoldsResponse;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileResponse;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

/** TEAM/ORGの課金管理者が自スコープの確認待ちだけを扱う。 */
@RestController
@RequiredArgsConstructor
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequestMapping("/api/v1/me/billing/scopes/{scopeKind}/{scopeId}/price-reconcile")
@PreAuthorize("isAuthenticated()")
public class BillingScopePriceReconcileController {
    private final BillingScopePriceReconcileService service;

    @GetMapping("/holds")
    @Operation(operationId = "listScopeBillingPriceReconcileHolds")
    public ApiResponse<BillingScopePriceReconcileHoldsResponse> holds(
            @PathVariable("scopeKind") EntitlementScopeKind scopeKind, @PathVariable("scopeId") Long scopeId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.of(service.list(SecurityUtils.getCurrentUserId(), scopeKind, scopeId, page, size));
    }

    @GetMapping("/{contractId}")
    @Operation(operationId = "getScopeBillingPriceReconcileHold")
    public ApiResponse<BillingScopePriceReconcileResponse> detail(
            @PathVariable("scopeKind") EntitlementScopeKind scopeKind, @PathVariable("scopeId") Long scopeId,
            @PathVariable("contractId") UUID contractId) {
        return ApiResponse.of(service.detail(SecurityUtils.getCurrentUserId(), scopeKind, scopeId, contractId));
    }

    @PostMapping("/{contractId}/reconcile")
    @Operation(operationId = "reconcileScopeBillingContractPrice")
    public ApiResponse<BillingScopePriceReconcileResponse> reconcile(
            @PathVariable("scopeKind") EntitlementScopeKind scopeKind, @PathVariable("scopeId") Long scopeId,
            @PathVariable("contractId") UUID contractId) {
        return ApiResponse.of(service.reconcile(SecurityUtils.getCurrentUserId(), scopeKind, scopeId, contractId));
    }
}
