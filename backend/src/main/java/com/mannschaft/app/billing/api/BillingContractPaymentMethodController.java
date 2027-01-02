package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.billing.BillingContractPaymentMethodService;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.AvailableCard;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.Prepared;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.Preview;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.SetupChallenge;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 引継ぎ済みの契約について、請求担当が対象契約と変更カードを本人確認する。 */
@RestController
@RequestMapping("/api/v1/me/billing/contracts/{contractId}/payment-method")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class BillingContractPaymentMethodController {
    private static final String OPAQUE_REFERENCE = "[a-f0-9]{64}";

    private final BillingContractPaymentMethodService paymentMethod;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;

    record SetupStart(@NotNull UUID registrationId) { }

    record SetupConfirmation(@NotNull UUID registrationId,
                             @NotBlank @Size(max = 255) @Pattern(regexp = "seti_[A-Za-z0-9_]+") String setupIntentId) { }

    record Selection(@NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String cardId) { }

    record Transaction(@NotNull UUID transactionId,
                       @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String cardId,
                       @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String approvalContext) { }

    record Passkey(@NotNull UUID transactionId,
                   @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String cardId,
                   @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String approvalContext,
                   @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }

    record Email(@NotNull UUID transactionId,
                 @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String cardId,
                 @NotBlank @Pattern(regexp = OPAQUE_REFERENCE) String approvalContext,
                 @NotBlank @Size(max = 12) String code) { }

    @GetMapping
    @Operation(operationId = "previewBillingContractPaymentMethod")
    public ApiResponse<Preview> preview(@PathVariable UUID contractId, HttpServletRequest request) {
        return ApiResponse.of(paymentMethod.preview(meter(request), contractId));
    }

    @PostMapping("/setup-intents")
    @Operation(operationId = "startBillingContractPaymentMethodSetup")
    public ApiResponse<SetupChallenge> startSetup(@PathVariable UUID contractId, @Valid @RequestBody SetupStart input,
                                                   HttpServletRequest request) {
        return ApiResponse.of(paymentMethod.startSetup(meter(request), contractId, input.registrationId()));
    }

    @PostMapping("/setup-intents/confirm")
    @Operation(operationId = "confirmBillingContractPaymentMethodSetup")
    public ApiResponse<AvailableCard> confirmSetup(@PathVariable UUID contractId,
            @Valid @RequestBody SetupConfirmation input, HttpServletRequest request) {
        return ApiResponse.of(paymentMethod.confirmSetup(meter(request), contractId, input.registrationId(),
                input.setupIntentId()));
    }

    @PostMapping("/approvals/prepare")
    @Operation(operationId = "prepareBillingContractPaymentMethodApproval")
    public ApiResponse<Prepared> prepare(@PathVariable UUID contractId, @Valid @RequestBody Selection input,
                                         HttpServletRequest request) {
        return ApiResponse.of(paymentMethod.prepare(meter(request), contractId, input.cardId()));
    }

    @PostMapping("/approvals/passkey/begin")
    @Operation(operationId = "beginBillingContractPaymentMethodApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID contractId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        return approvals.beginPasskey(input.transactionId(), paymentMethod.challenge(
                meter(request), contractId, input.cardId(), input.approvalContext()));
    }

    @PostMapping("/approvals/passkey/complete")
    @Operation(operationId = "completeBillingContractPaymentMethodApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID contractId, @Valid @RequestBody Passkey input,
                                        HttpServletRequest request) {
        approvals.completePasskey(input.transactionId(), paymentMethod.challenge(
                meter(request), contractId, input.cardId(), input.approvalContext()), input.assertion());
        return ApiResponse.of("success");
    }

    @PostMapping("/approvals/email/send")
    @Operation(operationId = "sendBillingContractPaymentMethodApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID contractId,
            @Valid @RequestBody Transaction input, HttpServletRequest request) {
        return ApiResponse.of(approvals.sendEmail(input.transactionId(), paymentMethod.challenge(
                meter(request), contractId, input.cardId(), input.approvalContext())));
    }

    @PostMapping("/approvals/email/verify")
    @Operation(operationId = "verifyBillingContractPaymentMethodApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID contractId, @Valid @RequestBody Email input,
                                      HttpServletRequest request) {
        approvals.verifyEmail(input.transactionId(), paymentMethod.challenge(
                meter(request), contractId, input.cardId(), input.approvalContext()), input.code());
        return ApiResponse.of("success");
    }

    @PostMapping
    @Operation(operationId = "updateBillingContractPaymentMethod")
    public ApiResponse<Preview> apply(@PathVariable UUID contractId, @Valid @RequestBody Transaction input,
                                      HttpServletRequest request) {
        return ApiResponse.of(paymentMethod.apply(meter(request), contractId, input.cardId(),
                input.transactionId(), input.approvalContext()));
    }

    private PaymentApprovalActor meter(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
}
