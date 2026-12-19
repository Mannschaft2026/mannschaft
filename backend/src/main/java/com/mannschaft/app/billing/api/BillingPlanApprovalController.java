package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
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

/** サーバー見積りに対するプラン変更の本人確認。 */
@RestController
@RequestMapping("/api/v1/me/billing/contracts/{contractId}/changes/approvals")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class BillingPlanApprovalController {
    private final BillingPlanApprovalService plan;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;
    record Preview(@NotNull UUID previewId) { }
    record Transaction(@NotNull UUID previewId, @NotNull UUID transactionId) { }
    record Passkey(@NotNull UUID previewId, @NotNull UUID transactionId,
                   @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    record Email(@NotNull UUID previewId, @NotNull UUID transactionId, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存課金契約の変更に必要な本人確認をゲート状態にかかわらず行うため")
    @PostMapping("/prepare")
    @Operation(operationId = "prepareBillingPlanChangeApproval")
    public ApiResponse<BillingPlanApprovalService.Prepared> prepare(@PathVariable UUID contractId,
            @Valid @RequestBody Preview input, HttpServletRequest request) {
        return ApiResponse.of(plan.prepare(actor(request), contractId, input.previewId()));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存課金契約の変更に必要な本人確認をゲート状態にかかわらず行うため")
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginBillingPlanChangeApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID contractId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(input.transactionId(), plan.resolve(actor, contractId, input.previewId()).binding());
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存課金契約の変更に必要な本人確認をゲート状態にかかわらず行うため")
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeBillingPlanChangeApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID contractId, @Valid @RequestBody Passkey input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(input.transactionId(), plan.resolve(actor, contractId, input.previewId()).binding(), input.assertion());
        return ApiResponse.of("success");
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存課金契約の変更に必要な本人確認をゲート状態にかかわらず行うため")
    @PostMapping("/email/send")
    @Operation(operationId = "sendBillingPlanChangeApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID contractId, @Valid @RequestBody Transaction input, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(input.transactionId(), plan.resolve(actor, contractId, input.previewId()).binding()));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存課金契約の変更に必要な本人確認をゲート状態にかかわらず行うため")
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyBillingPlanChangeApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID contractId, @Valid @RequestBody Email input, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(input.transactionId(), plan.resolve(actor, contractId, input.previewId()).binding(), input.code());
        return ApiResponse.of("success");
    }
}
