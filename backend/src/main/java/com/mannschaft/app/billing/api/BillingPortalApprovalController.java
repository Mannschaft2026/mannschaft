package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Portal を開くための取引確認。個別操作の価格は発行時点では未確定。 */
@RestController
@RequestMapping("/api/v1/me/billing/portal-sessions/approvals")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class BillingPortalApprovalController {
    private final BillingPortalApprovalService portal;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;

    record Scope(@NotNull EntitlementScopeKind scopeKind, @NotNull Long scopeId) { }
    record Transaction(@NotNull EntitlementScopeKind scopeKind, @NotNull Long scopeId,
                       @NotNull UUID transactionId) { }
    record Passkey(@NotNull EntitlementScopeKind scopeKind, @NotNull Long scopeId,
                   @NotNull UUID transactionId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull EntitlementScopeKind scopeKind, @NotNull Long scopeId,
                 @NotNull UUID transactionId, @NotNull String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }

    @PostMapping("/prepare")
    @Operation(operationId = "prepareBillingPortalApproval")
    public ApiResponse<BillingPortalApprovalService.Prepared> prepare(@Valid @RequestBody Scope input, HttpServletRequest request) {
        return ApiResponse.of(portal.prepare(actor(request), input.scopeKind(), input.scopeId()));
    }

    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginBillingPortalApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(input.transactionId(), portal.resolve(actor, input.scopeKind(), input.scopeId()).binding());
    }

    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeBillingPortalApprovalPasskey")
    public ApiResponse<String> complete(@Valid @RequestBody Passkey input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(input.transactionId(), portal.resolve(actor, input.scopeKind(), input.scopeId()).binding(), input.assertion());
        return ApiResponse.of("success");
    }

    @PostMapping("/email/send")
    @Operation(operationId = "sendBillingPortalApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(input.transactionId(), portal.resolve(actor, input.scopeKind(), input.scopeId()).binding()));
    }

    @PostMapping("/email/verify")
    @Operation(operationId = "verifyBillingPortalApprovalEmailCode")
    public ApiResponse<String> verify(@Valid @RequestBody Email input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(input.transactionId(), portal.resolve(actor, input.scopeKind(), input.scopeId()).binding(), input.code());
        return ApiResponse.of("success");
    }
}
