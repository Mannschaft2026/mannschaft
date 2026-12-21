package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldResponse;
import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldsResponse;
import com.mannschaft.app.common.ApiResponse;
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

/** 販売・変更の停止理由を調べ、一致を確認してから安全に復旧する運営窓口。 */
@RestController
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequestMapping("/api/v1/system-admin/billing/price-reconcile")
@RequiredArgsConstructor
public class BillingPriceReconcileAdminController {
    private final BillingPriceReconcileAdminService service;

    @GetMapping("/holds")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Operation(operationId = "listBillingPriceReconcileHolds", summary = "料金の確認待ち一覧")
    public ApiResponse<BillingPriceReconcileHoldsResponse> holds(
            @RequestParam(value = "contractId", required = false) UUID contractId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.of(service.list(contractId, page, size));
    }

    @PostMapping("/{contractId}/reconcile")
    @PreAuthorize("hasRole('SYSTEM_ADMIN')")
    @Operation(operationId = "reconcileBillingContractPrice", summary = "料金を再照合する")
    public ApiResponse<BillingPriceReconcileHoldResponse> reconcile(@PathVariable("contractId") UUID contractId) {
        return ApiResponse.of(service.reconcile(contractId));
    }
}
