package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.TeamContentCapGuard;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.service.PaymentRequestApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 承認段階ごとに現在の権限と請求内容を確認する。 */
// 各段階で actor とチーム上限を確認し、PaymentRequestApprovalService が請求帰属と管理権限を検証する。
@AuthorizedInService
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/payment-requests/{id}/approvals")
@RequiredArgsConstructor
public class TeamPaymentRequestApprovalController {
    private final PaymentRequestApprovalService details;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;
    private final TeamContentCapGuard cap;

    public record ApprovalRequest(@NotNull UUID transactionId) { }
    public record PasskeyRequest(@NotNull UUID transactionId,
                                 @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record EmailRequest(@NotNull UUID transactionId, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request, Long teamId) {
        var actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        cap.requireWithinCap(actor.userId(), teamId, MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
        return actor;
    }
    private com.mannschaft.app.auth.service.PaymentApprovalStore.Binding binding(Long teamId, UUID id,
                                                                                 PaymentApprovalActor actor) {
        return details.confirmationDetails(teamId, id, actor.userId(), actor.sessionHash()).binding();
    }
    @PostMapping("/prepare")
    @Operation(operationId = "prepareTeamPaymentRequestApproval")
    public ApiResponse<PaymentRequestApprovalService.Prepared> prepare(@PathVariable Long teamId, @PathVariable UUID id,
                                                                       HttpServletRequest request) {
        var actor = actor(request, teamId);
        return ApiResponse.of(details.prepare(teamId, id, actor.userId(), actor.sessionHash()));
    }
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginTeamPaymentRequestApprovalPasskey")
    public Object begin(@PathVariable Long teamId, @PathVariable UUID id, @Valid @RequestBody ApprovalRequest body,
                        HttpServletRequest request) {
        var actor = actor(request, teamId);
        return approvals.beginPasskey(body.transactionId(), binding(teamId, id, actor));
    }
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeTeamPaymentRequestApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable Long teamId, @PathVariable UUID id,
                                        @Valid @RequestBody PasskeyRequest body, HttpServletRequest request) {
        var actor = actor(request, teamId);
        approvals.completePasskey(body.transactionId(), binding(teamId, id, actor), body.assertion());
        return ApiResponse.of("OK");
    }
    @PostMapping("/email/send")
    @Operation(operationId = "sendTeamPaymentRequestApprovalEmailCode")
    public Object send(@PathVariable Long teamId, @PathVariable UUID id, @Valid @RequestBody ApprovalRequest body,
                       HttpServletRequest request) {
        var actor = actor(request, teamId);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), binding(teamId, id, actor)));
    }
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyTeamPaymentRequestApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable Long teamId, @PathVariable UUID id,
                                      @Valid @RequestBody EmailRequest body, HttpServletRequest request) {
        var actor = actor(request, teamId);
        approvals.verifyEmail(body.transactionId(), binding(teamId, id, actor), body.code());
        return ApiResponse.of("OK");
    }
}
