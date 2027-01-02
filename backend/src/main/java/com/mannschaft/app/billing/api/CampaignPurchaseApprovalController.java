package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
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

/** 割引購入の確定内容を本人・セッションに結び付けて再認証する。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/billing/campaign-purchases/{id}/approvals")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class CampaignPurchaseApprovalController {
    private final CampaignCheckoutService purchases;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;

    @Schema(name = "CampaignPurchaseApprovalPrepared")
    public record Prepared(UUID approvalId) { }
    @Schema(name = "CampaignPurchaseApprovalRequest")
    public record ApprovalRequest(@NotNull UUID approvalId) { }
    @Schema(name = "CampaignPurchaseApprovalPasskeyRequest")
    public record PasskeyRequest(@NotNull UUID approvalId,
                                 @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    @Schema(name = "CampaignPurchaseApprovalEmailRequest")
    public record EmailRequest(@NotNull UUID approvalId, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        return actor;
    }
    @PostMapping("/prepare")
    @Operation(operationId = "prepareCampaignPurchaseApproval")
    public ApiResponse<Prepared> prepare(@PathVariable UUID id, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(new Prepared(approvals.prepare(purchases.confirmationBinding(actor, id))));
    }
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginCampaignPurchaseApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID id,
            @Valid @RequestBody ApprovalRequest body, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.approvalId(), purchases.confirmationBinding(actor, id));
    }
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeCampaignPurchaseApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID id, @Valid @RequestBody PasskeyRequest body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.approvalId(), purchases.confirmationBinding(actor, id), body.assertion());
        return ApiResponse.of("OK");
    }
    @PostMapping("/email/send")
    @Operation(operationId = "sendCampaignPurchaseApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID id, @Valid @RequestBody ApprovalRequest body, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.approvalId(), purchases.confirmationBinding(actor, id)));
    }
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyCampaignPurchaseApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID id, @Valid @RequestBody EmailRequest body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.approvalId(), purchases.confirmationBinding(actor, id), body.code());
        return ApiResponse.of("OK");
    }
}
