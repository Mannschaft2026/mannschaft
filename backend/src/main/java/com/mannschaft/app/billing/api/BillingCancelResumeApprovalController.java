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
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 解約撤回で再開される請求を確認し、本人確認する。 */
@RestController
@RequestMapping("/api/v1/me/billing/contracts/{contractId}/cancel/approvals")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
public class BillingCancelResumeApprovalController {
    private final BillingCancelResumeApprovalService service;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;
    record Prepare(@NotNull @PositiveOrZero Long version, @NotBlank @Size(max = 36) String idempotencyKey) { }
    record Transaction(@NotNull @PositiveOrZero Long version, @NotBlank @Size(max = 36) String idempotencyKey,
                       @NotNull UUID transactionId) { }
    record Passkey(@NotNull @PositiveOrZero Long version, @NotBlank @Size(max = 36) String idempotencyKey,
                   @NotNull UUID transactionId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull @PositiveOrZero Long version, @NotBlank @Size(max = 36) String idempotencyKey,
                 @NotNull UUID transactionId, @NotBlank @Size(max = 12) String code) { }
    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request); rateLimit.check(request, actor); return actor;
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存契約の解約撤回の本人確認")
    @PostMapping("/prepare")
    @Operation(operationId = "prepareBillingCancelResumeApproval")
    public ApiResponse<BillingCancelResumeApprovalService.Prepared> prepare(@PathVariable UUID contractId,
            @Valid @RequestBody Prepare input, HttpServletRequest request) {
        return ApiResponse.of(service.prepare(actor(request), contractId, input.version(), input.idempotencyKey()));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存契約の解約撤回の本人確認")
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginBillingCancelResumeApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID contractId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var a = actor(request); return approvals.beginPasskey(input.transactionId(), service.resolve(a, contractId, input.version(), input.idempotencyKey()).binding());
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存契約の解約撤回の本人確認")
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeBillingCancelResumeApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID contractId, @Valid @RequestBody Passkey input, HttpServletRequest request) {
        var a = actor(request); approvals.completePasskey(input.transactionId(), service.resolve(a, contractId, input.version(), input.idempotencyKey()).binding(), input.assertion()); return ApiResponse.of("success");
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存契約の解約撤回の本人確認")
    @PostMapping("/email/send")
    @Operation(operationId = "sendBillingCancelResumeApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID contractId, @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var a = actor(request); return ApiResponse.of(approvals.sendEmail(input.transactionId(), service.resolve(a, contractId, input.version(), input.idempotencyKey()).binding()));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存契約の解約撤回の本人確認")
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyBillingCancelResumeApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID contractId, @Valid @RequestBody Email input, HttpServletRequest request) {
        var a = actor(request); approvals.verifyEmail(input.transactionId(), service.resolve(a, contractId, input.version(), input.idempotencyKey()).binding(), input.code()); return ApiResponse.of("success");
    }
}
