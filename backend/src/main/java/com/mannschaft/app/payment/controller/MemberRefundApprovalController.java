package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.dto.MemberRefundExecutionResponse;
import com.mannschaft.app.payment.service.MemberRefundApprovalService;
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

/** 署名済み本人を検証し、各段階で返金 scope 管理権限・元決済・残額を再照合する。 */
@AuthorizedInService
@RestController
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequestMapping("/api/v1/{scopeType}/{scopeId}/payment-items/{itemId}/payments/{paymentId}/refund/approvals")
@RequiredArgsConstructor
public class MemberRefundApprovalController {
    private final MemberRefundApprovalService refunds;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;

    public record Transaction(@NotNull UUID transactionId) { }
    public record Recovery(UUID attemptId) { }
    public record Passkey(@NotNull UUID transactionId, @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record Email(@NotNull UUID transactionId, @NotBlank String code) { }

    private MemberRefundApprovalService.Scope scope(String value) {
        return switch (value) {
            case "teams" -> MemberRefundApprovalService.Scope.TEAM;
            case "organizations" -> MemberRefundApprovalService.Scope.ORGANIZATION;
            default -> throw new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
        };
    }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        return actor;
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/prepare")
    @Operation(operationId = "prepareMemberRefundApproval")
    public ApiResponse<MemberRefundApprovalService.Prepared> prepare(@PathVariable String scopeType,
            @PathVariable Long scopeId, @PathVariable Long itemId, @PathVariable Long paymentId, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(refunds.prepare(scope(scopeType), scopeId, itemId, paymentId, actor));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/recovery/prepare")
    @Operation(operationId = "prepareMemberRefundRecoveryApproval")
    public ApiResponse<MemberRefundApprovalService.Prepared> prepareRecovery(@PathVariable String scopeType,
            @PathVariable Long scopeId, @PathVariable Long itemId, @PathVariable Long paymentId,
            @RequestBody @Valid Recovery body, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(refunds.prepareRecovery(scope(scopeType), scopeId, itemId, paymentId, body.attemptId(), actor));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/recovery/complete")
    @Operation(operationId = "completeMemberRefundRecovery")
    public ApiResponse<MemberRefundExecutionResponse> recover(@PathVariable String scopeType,
            @PathVariable Long scopeId, @PathVariable Long itemId, @PathVariable Long paymentId,
            @RequestBody @Valid Transaction body, HttpServletRequest request) {
        var actor = actor(request);
        var result = refunds.recover(scope(scopeType), scopeId, itemId, paymentId, body.transactionId(), actor);
        return ApiResponse.of(new MemberRefundExecutionResponse(result.attemptId(), result.status().name()));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginMemberRefundApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable String scopeType,
            @PathVariable Long scopeId, @PathVariable Long itemId, @PathVariable Long paymentId,
            @RequestBody @Valid Transaction body, HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.transactionId(), refunds.currentBinding(scope(scopeType), scopeId, itemId, paymentId, body.transactionId(), actor));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeMemberRefundApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable Long itemId, @PathVariable Long paymentId, @RequestBody @Valid Passkey body,
            HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.transactionId(), refunds.currentBinding(scope(scopeType), scopeId, itemId, paymentId, body.transactionId(), actor), body.assertion());
        return ApiResponse.of("success");
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/email/send")
    @Operation(operationId = "sendMemberRefundApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable Long itemId, @PathVariable Long paymentId, @RequestBody @Valid Transaction body,
            HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), refunds.currentBinding(scope(scopeType), scopeId, itemId, paymentId, body.transactionId(), actor)));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "既存決済の返金義務を履行するため")
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyMemberRefundApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable String scopeType, @PathVariable Long scopeId,
            @PathVariable Long itemId, @PathVariable Long paymentId, @RequestBody @Valid Email body,
            HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.transactionId(), refunds.currentBinding(scope(scopeType), scopeId, itemId, paymentId, body.transactionId(), actor), body.code());
        return ApiResponse.of("success");
    }
}
