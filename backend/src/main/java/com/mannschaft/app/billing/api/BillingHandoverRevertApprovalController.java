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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** BillingPayerHandoverTxService が対象スコープ、現行管理者、手動介入状態を毎段階で再照合する。 */
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/{scopeType:teams|organizations}/{scopeId}/billing/payer-handover-requests/{handoverId}/resume/revert-approvals")
@RequiredArgsConstructor
class BillingHandoverRevertApprovalController {
    private static final String REACHABLE_REASON = "旧契約の継続に必要な本人確認";
    private final BillingHandoverRevertApprovalService revert;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limits;

    record Approval(@NotNull UUID transactionId) { }
    record Passkey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull UUID transactionId, @NotBlank String code) { }

    @PostMapping("/prepare")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    @Operation(operationId = "prepareBillingHandoverRevertApproval",
            summary = "引継ぎ失敗時の旧契約継続を確認する",
            description = "今回の請求額は0。次回請求額・通貨・期日と現在の既定カードを確認する。"
                    + "次回の実際の請求には、Stripeの請求時点で有効な既定カードを使う。"
                    + "送信前に条件が変わった場合は、同じ引継ぎで新しい条件を確認して承認し直す。")
    public ApiResponse<BillingHandoverRevertApprovalService.Prepared> prepare(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            HttpServletRequest request) {
        return ApiResponse.of(revert.prepare(kind(scopeType), scopeId, handoverId, actor(request)));
    }

    @PostMapping("/passkey/begin")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    @Operation(operationId = "beginBillingHandoverRevertApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Approval approval, HttpServletRequest request) {
        return approvals.beginPasskey(approval.transactionId(), binding(scopeType, scopeId, handoverId, request));
    }

    @PostMapping("/passkey/complete")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    @Operation(operationId = "completeBillingHandoverRevertApprovalPasskey")
    public ApiResponse<String> complete(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Passkey approval, HttpServletRequest request) {
        approvals.completePasskey(approval.transactionId(), binding(scopeType, scopeId, handoverId, request), approval.assertion());
        return ApiResponse.of("OK");
    }

    @PostMapping("/email/send")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    @Operation(operationId = "sendBillingHandoverRevertApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Approval approval, HttpServletRequest request) {
        return ApiResponse.of(approvals.sendEmail(approval.transactionId(), binding(scopeType, scopeId, handoverId, request)));
    }

    @PostMapping("/email/verify")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = REACHABLE_REASON)
    @Operation(operationId = "verifyBillingHandoverRevertApprovalEmailCode")
    public ApiResponse<String> verify(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable UUID handoverId,
            @Valid @RequestBody Email approval, HttpServletRequest request) {
        approvals.verifyEmail(approval.transactionId(), binding(scopeType, scopeId, handoverId, request), approval.code());
        return ApiResponse.of("OK");
    }

    private EntitlementScopeKind kind(String scopeType) {
        return "teams".equals(scopeType) ? EntitlementScopeKind.TEAM : EntitlementScopeKind.ORG;
    }

    private PaymentApprovalStore.ApprovalBinding binding(String scopeType, Long scopeId, UUID handoverId,
                                                 HttpServletRequest request) {
        return revert.binding(kind(scopeType), scopeId, handoverId, actor(request));
    }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        limits.check(request, actor);
        return actor;
    }
}
