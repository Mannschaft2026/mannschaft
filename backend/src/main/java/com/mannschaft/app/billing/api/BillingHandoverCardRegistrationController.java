package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingHandoverCardRegistration;
import com.mannschaft.app.billing.BillingHandoverCardRegistration.RegisteredCard;
import com.mannschaft.app.billing.BillingHandoverCardRegistration.Started;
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
import jakarta.validation.constraints.Size;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Billingのスコープ・引継ぎ候補の再照合を通した、Stripeへのカード登録。 */
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/{scopeType:teams|organizations}/{scopeId}/billing/payer-handover-requests/{handoverId}/card-setup")
@RequiredArgsConstructor
class BillingHandoverCardRegistrationController {
    private static final String REACHABLE_REASON = "請求担当引継ぎ専用カードの登録に必要";
    private final BillingHandoverCardRegistration registration;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limits;

    record Approval(@NotNull UUID approvalId) { }
    record Passkey(@NotNull UUID approvalId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull UUID approvalId, @NotBlank @Size(max = 12) String code) { }
    record Card(UUID registrationId, String brand, String last4) {
        private static Card of(RegisteredCard card) {
            return new Card(card.registrationId(), card.brand(), card.last4());
        }
    }

    @PostMapping("/approvals/prepare")
    @Operation(operationId = "prepareBillingHandoverCardSetupApproval")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<Approval> prepare(@PathVariable String scopeType, @PathVariable Long scopeId,
                                         @PathVariable UUID handoverId, HttpServletRequest request) {
        return ApiResponse.of(new Approval(approvals.prepare(binding(scopeType, scopeId, handoverId, request))));
    }

    @PostMapping("/approvals/passkey/begin")
    @Operation(operationId = "beginBillingHandoverCardSetupApprovalPasskey")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, @Valid @RequestBody Approval body, HttpServletRequest request) {
        return approvals.beginPasskey(body.approvalId(), binding(scopeType, scopeId, handoverId, request));
    }

    @PostMapping("/approvals/passkey/complete")
    @Operation(operationId = "completeBillingHandoverCardSetupApprovalPasskey")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<String> complete(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, @Valid @RequestBody Passkey body, HttpServletRequest request) {
        approvals.completePasskey(body.approvalId(), binding(scopeType, scopeId, handoverId, request), body.assertion());
        return ApiResponse.of("OK");
    }

    @PostMapping("/approvals/email/send")
    @Operation(operationId = "sendBillingHandoverCardSetupApprovalEmailCode")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, @Valid @RequestBody Approval body, HttpServletRequest request) {
        return ApiResponse.of(approvals.sendEmail(body.approvalId(), binding(scopeType, scopeId, handoverId, request)));
    }

    @PostMapping("/approvals/email/verify")
    @Operation(operationId = "verifyBillingHandoverCardSetupApprovalEmailCode")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<String> verify(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, @Valid @RequestBody Email body, HttpServletRequest request) {
        approvals.verifyEmail(body.approvalId(), binding(scopeType, scopeId, handoverId, request), body.code());
        return ApiResponse.of("OK");
    }

    @PostMapping("/setup-intent")
    @Operation(operationId = "createBillingHandoverCardSetupIntent")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ResponseEntity<ApiResponse<Started>> start(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, HttpServletRequest request,
            @RequestHeader(value = "Payment-Approval-Id", required = false) UUID approvalId) {
        var result = registration.start(kind(scopeType), scopeId, handoverId, actor(request), approvalId);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(ApiResponse.of(result));
    }

    @PostMapping("/{registrationId}/confirm")
    @Operation(operationId = "confirmBillingHandoverCardSetupIntent")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ApiResponse<Card> confirm(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, @PathVariable UUID registrationId, HttpServletRequest request) {
        return ApiResponse.of(Card.of(registration.confirm(kind(scopeType), scopeId, handoverId, actor(request), registrationId)));
    }

    @GetMapping
    @Operation(operationId = "getBillingHandoverRegisteredCard")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    public ResponseEntity<ApiResponse<Card>> getCard(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable UUID handoverId, HttpServletRequest request) {
        Card card = registration.findConfirmed(kind(scopeType), scopeId, handoverId, PaymentApprovalActor.require(request))
                .map(Card::of).orElse(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(card));
    }

    private ActionBinding binding(String scopeType, Long scopeId, UUID handoverId, HttpServletRequest request) {
        return registration.binding(kind(scopeType), scopeId, handoverId, actor(request));
    }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        limits.check(request, actor);
        return actor;
    }

    private EntitlementScopeKind kind(String scopeType) {
        return "teams".equals(scopeType) ? EntitlementScopeKind.TEAM : EntitlementScopeKind.ORG;
    }
}
