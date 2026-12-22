package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 各段階で対象スコープ、現行管理者、引継ぎ候補者を再照合する。 */
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/{scopeType:teams|organizations}/{scopeId}/billing/payer-handover-requests/{handoverId}/acceptance/approvals")
@RequiredArgsConstructor
class BillingHandoverAcceptanceApprovalController {
    private static final String REACHABLE_REASON = "請求担当の引継ぎ完了に必要な本人確認";
    private final BillingHandoverAcceptanceApprovalService acceptance;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limits;

    record Approval(@NotNull UUID transactionId) { }
    record Passkey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull UUID transactionId, @NotBlank String code) { }

    @GetMapping
    @Operation(operationId = "getBillingHandoverFirstPaymentState")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<BillingHandoverAcceptanceApprovalService.State> state(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            HttpServletRequest request) {
        return ApiResponse.of(acceptance.state(kind(scopeType), scopeId, handoverId, actor(request)));
    }

    @PostMapping("/prepare")
    @Operation(operationId = "prepareBillingHandoverAcceptanceApproval")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<BillingHandoverAcceptanceApprovalService.Prepared> prepare(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            HttpServletRequest request) {
        return ApiResponse.of(acceptance.prepare(kind(scopeType), scopeId, handoverId, actor(request)));
    }

    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginBillingHandoverAcceptanceApprovalPasskey")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Approval approval, HttpServletRequest request) {
        return approvals.beginPasskey(approval.transactionId(), binding(scopeType, scopeId, handoverId, request));
    }

    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeBillingHandoverAcceptanceApprovalPasskey")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<String> complete(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Passkey approval, HttpServletRequest request) {
        approvals.completePasskey(approval.transactionId(), binding(scopeType, scopeId, handoverId, request), approval.assertion());
        return ApiResponse.of("OK");
    }

    @PostMapping("/email/send")
    @Operation(operationId = "sendBillingHandoverAcceptanceApprovalEmailCode")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<MfaEmailSendResponse> send(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Approval approval, HttpServletRequest request) {
        return ApiResponse.of(approvals.sendEmail(approval.transactionId(), binding(scopeType, scopeId, handoverId, request)));
    }

    @PostMapping("/email/verify")
    @Operation(operationId = "verifyBillingHandoverAcceptanceApprovalEmailCode")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<String> verify(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Email approval, HttpServletRequest request) {
        approvals.verifyEmail(approval.transactionId(), binding(scopeType, scopeId, handoverId, request), approval.code());
        return ApiResponse.of("OK");
    }

    private EntitlementScopeKind kind(String scopeType) {
        return "teams".equals(scopeType) ? EntitlementScopeKind.TEAM : EntitlementScopeKind.ORG;
    }

    private PaymentApprovalStore.Binding binding(String scopeType, Long scopeId, UUID handoverId,
                                                 HttpServletRequest request) {
        return acceptance.binding(kind(scopeType), scopeId, handoverId, actor(request));
    }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        limits.check(request, actor);
        return actor;
    }
}
