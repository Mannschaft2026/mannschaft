package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.service.MemberPaymentBatchApprovalService;
import com.mannschaft.app.payment.service.MemberPaymentBatchCheckoutService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 消費済みのまとめ承認を明細試行へ配線する。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/payable-dues/batch/checkout")
@RequiredArgsConstructor
public class MemberPaymentBatchCheckoutController {
    private final MemberPaymentBatchCheckoutService checkout;

    @AuthorizedInService
    @PostMapping("/open")
    @Operation(operationId = "openApprovedMemberPaymentBatchCheckout")
    public ResponseEntity<?> open(@Valid @RequestBody MemberPaymentBatchApprovalService.Request body,
                                  HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(checkout.open(body, PaymentApprovalActor.require(request))));
    }

    @AuthorizedInService
    @PostMapping("/lines/{lineId}")
    @Operation(operationId = "checkoutApprovedMemberPaymentBatchLine")
    public ResponseEntity<?> checkoutLine(@PathVariable UUID lineId,
            @Valid @RequestBody MemberPaymentBatchApprovalService.Request body, HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(checkout.checkoutLine(body, lineId, PaymentApprovalActor.require(request))));
    }
}
