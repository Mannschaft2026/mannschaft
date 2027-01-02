package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 別トークンから同じ保留中 3DS に戻る場合の本人確認。 */
@RestController
@RequestMapping("/api/v1/me/billing/contracts/{contractId}/changes/{changeId}/payment-action/approvals")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class BillingPlanContinuationApprovalController {
    private final BillingPlanContinuationApprovalService continuation;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;
    record Transaction(@NotNull UUID transactionId) { }
    record Passkey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull UUID transactionId, @NotBlank String code) { }
    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "進行中の課金に戻る本人確認を常時行うため")
    @PostMapping("/prepare")
    @Operation(operationId = "prepareBillingPlanPaymentContinuationApproval")
    public ApiResponse<BillingPlanContinuationApprovalService.Prepared> prepare(@PathVariable UUID contractId,
            @PathVariable UUID changeId, HttpServletRequest request) {
        return ApiResponse.of(continuation.prepare(actor(request), contractId, changeId));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "進行中の課金に戻る本人確認を常時行うため")
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginBillingPlanPaymentContinuationApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID contractId, @PathVariable UUID changeId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(input.transactionId(), continuation.resolve(actor, contractId, changeId).binding());
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "進行中の課金に戻る本人確認を常時行うため")
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeBillingPlanPaymentContinuationApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID contractId, @PathVariable UUID changeId,
            @Valid @RequestBody Passkey input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(input.transactionId(), continuation.resolve(actor, contractId, changeId).binding(), input.assertion());
        return ApiResponse.of("success");
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "進行中の課金に戻る本人確認を常時行うため")
    @PostMapping("/email/send")
    @Operation(operationId = "sendBillingPlanPaymentContinuationApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID contractId, @PathVariable UUID changeId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(input.transactionId(), continuation.resolve(actor, contractId, changeId).binding()));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "進行中の課金に戻る本人確認を常時行うため")
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyBillingPlanPaymentContinuationApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID contractId, @PathVariable UUID changeId,
            @Valid @RequestBody Email input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(input.transactionId(), continuation.resolve(actor, contractId, changeId).binding(), input.code());
        return ApiResponse.of("success");
    }
}
