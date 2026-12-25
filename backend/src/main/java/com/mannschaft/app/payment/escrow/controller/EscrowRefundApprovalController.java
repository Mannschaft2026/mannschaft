package com.mannschaft.app.payment.escrow.controller;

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
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.escrow.EscrowRefundApprovalService;
import com.mannschaft.app.payment.escrow.EscrowRefundRecoveryService;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.escrow.dto.RefundRequest;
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

/** 各操作で署名済み本人と受取 scope の現管理権限・エスクロー返金内容を確認する。 */
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/payment/escrow/{id}/refund/approvals")
@RequiredArgsConstructor
public class EscrowRefundApprovalController {
    private final EscrowRefundApprovalService refunds;
    private final EscrowRefundRecoveryService recovery;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;

    public record Transaction(@NotNull UUID transactionId, @NotNull @Valid RefundRequest refund) { }
    public record RecoveryTx(@NotNull UUID transactionId) { }
    public record RecoveryPasskey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record RecoveryEmail(@NotNull UUID transactionId, @NotBlank String code) { }
    public record Passkey(@NotNull UUID transactionId, @NotNull @Valid RefundRequest refund,
                          @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record Email(@NotNull UUID transactionId, @NotNull @Valid RefundRequest refund, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        return actor;
    }
    private EscrowRefundApprovalService.Request input(RefundRequest request) {
        return new EscrowRefundApprovalService.Request(request.amount(), request.feeBearer(), request.reason(), request.reasonDetail());
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存エスクローの返金義務を履行するため")
    @PostMapping("/prepare")
    @Operation(operationId = "prepareEscrowRefundApproval")
    public ApiResponse<EscrowRefundApprovalService.Prepared> prepare(@PathVariable UUID id,
            @RequestBody @Valid RefundRequest request, HttpServletRequest httpRequest) {
        var actor = actor(httpRequest);
        return ApiResponse.of(refunds.prepare(id, input(request), actor));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/prepare")
    public ApiResponse<EscrowRefundApprovalService.Prepared> prepareRecovery(@PathVariable UUID id, HttpServletRequest request) {
        return ApiResponse.of(recovery.prepare(id, actor(request)));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/passkey/begin")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> recoveryBegin(@PathVariable UUID id,
            @RequestBody @Valid RecoveryTx body, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.transactionId(), recovery.currentBinding(id, body.transactionId(), actor));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/passkey/complete")
    public ApiResponse<String> recoveryPasskey(@PathVariable UUID id,
            @RequestBody @Valid RecoveryPasskey body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.transactionId(), recovery.currentBinding(id, body.transactionId(), actor), body.assertion());
        return ApiResponse.of("success");
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/email/send")
    public ApiResponse<MfaEmailSendResponse> recoverySend(@PathVariable UUID id,
            @RequestBody @Valid RecoveryTx body, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), recovery.currentBinding(id, body.transactionId(), actor)));
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/email/verify")
    public ApiResponse<String> recoveryEmail(@PathVariable UUID id,
            @RequestBody @Valid RecoveryEmail body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.transactionId(), recovery.currentBinding(id, body.transactionId(), actor), body.code());
        return ApiResponse.of("success");
    }
    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存返金の状況を確認するため")
    @PostMapping("/recovery/complete")
    public ApiResponse<ConnectChargeService.RefundResult> recoveryComplete(@PathVariable UUID id,
            @RequestBody @Valid RecoveryTx body, HttpServletRequest request) {
        return ApiResponse.of(recovery.recover(id, body.transactionId(), actor(request)));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存エスクローの返金義務を履行するため")
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginEscrowRefundApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID id,
            @RequestBody @Valid Transaction body, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.transactionId(), refunds.currentBinding(id, body.transactionId(), input(body.refund()), actor));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存エスクローの返金義務を履行するため")
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeEscrowRefundApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID id, @RequestBody @Valid Passkey body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.transactionId(), refunds.currentBinding(id, body.transactionId(), input(body.refund()), actor), body.assertion());
        return ApiResponse.of("success");
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存エスクローの返金義務を履行するため")
    @PostMapping("/email/send")
    @Operation(operationId = "sendEscrowRefundApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID id, @RequestBody @Valid Transaction body,
            HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), refunds.currentBinding(id, body.transactionId(), input(body.refund()), actor)));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存エスクローの返金義務を履行するため")
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyEscrowRefundApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID id, @RequestBody @Valid Email body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.transactionId(), refunds.currentBinding(id, body.transactionId(), input(body.refund()), actor), body.code());
        return ApiResponse.of("success");
    }
}
