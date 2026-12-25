package com.mannschaft.app.payment.escrow.controller;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.escrow.EscrowPaymentApprovalService;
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

/** 募集謝礼の支払者が、確定内容を確認して決済情報を取得する。
 * 各操作は署名済み本人を照合し、EscrowPaymentApprovalService が取引の支払者と状態を毎回検査する。 */
@AuthorizedInService
@RestController
@RequestMapping("/api/v1/payment/escrow/{id}/approvals")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequiredArgsConstructor
public class EscrowPaymentApprovalController {
    private final EscrowPaymentApprovalService escrow;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;

    public record Transaction(@NotNull UUID transactionId) { }
    public record Passkey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record Email(@NotNull UUID transactionId, @NotBlank String code) { }
    public record PaymentIntent(String clientSecret) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        return actor;
    }

    @PostMapping("/prepare")
    @Operation(operationId = "prepareEscrowPaymentApproval")
    public ApiResponse<EscrowPaymentApprovalService.Prepared> prepare(@PathVariable UUID id, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(escrow.prepare(id, actor.userId(), actor.sessionHash()));
    }

    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginEscrowPaymentApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID id,
            @RequestBody @Valid Transaction body, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.transactionId(), escrow.currentBinding(id, actor.userId(), actor.sessionHash()));
    }

    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeEscrowPaymentApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID id, @RequestBody @Valid Passkey body,
            HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.transactionId(), escrow.currentBinding(id, actor.userId(), actor.sessionHash()), body.assertion());
        return ApiResponse.of("success");
    }

    @PostMapping("/email/send")
    @Operation(operationId = "sendEscrowPaymentApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID id, @RequestBody @Valid Transaction body,
            HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), escrow.currentBinding(id, actor.userId(), actor.sessionHash())));
    }

    @PostMapping("/email/verify")
    @Operation(operationId = "verifyEscrowPaymentApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID id, @RequestBody @Valid Email body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.transactionId(), escrow.currentBinding(id, actor.userId(), actor.sessionHash()), body.code());
        return ApiResponse.of("success");
    }

    @PostMapping("/payment-intent")
    @Operation(operationId = "readApprovedEscrowPaymentIntent")
    public ApiResponse<PaymentIntent> paymentIntent(@PathVariable UUID id, @RequestBody @Valid Transaction body,
            HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        String secret = escrow.reserve(id, body.transactionId(), actor.userId(), actor.sessionHash());
        return ApiResponse.of(new PaymentIntent(secret));
    }
}
