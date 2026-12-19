package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.service.MembershipResumeApprovalService;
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

/** 継続集金の再開内容に対する本人確認。 */
@RestController
@RequiredArgsConstructor
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequestMapping("/api/v1/membership-subscriptions/{id}/resume/approvals")
public class MembershipResumeApprovalController {
    private final MembershipResumeApprovalService service;
    private final PaymentApprovalRateLimit rateLimit;

    public record ApprovalRequest(@NotNull UUID transactionId) { }
    public record PasskeyRequest(@NotNull UUID transactionId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }
    public record EmailRequest(@NotNull UUID transactionId, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }

    @AuthorizedInService
    @PostMapping("/prepare")
    @Operation(operationId = "prepareMembershipResumeApproval")
    public ApiResponse<MembershipResumeApprovalService.Prepared> prepare(@PathVariable UUID id, HttpServletRequest request) {
        return ApiResponse.of(service.prepare(id, actor(request)));
    }

    @AuthorizedInService
    @PostMapping("/passkey/begin")
    @Operation(operationId = "beginMembershipResumeApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable UUID id, @Valid @RequestBody ApprovalRequest body, HttpServletRequest request) {
        return service.begin(id, actor(request), body.transactionId());
    }

    @AuthorizedInService
    @PostMapping("/passkey/complete")
    @Operation(operationId = "completeMembershipResumeApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable UUID id, @Valid @RequestBody PasskeyRequest body, HttpServletRequest request) {
        service.complete(id, actor(request), body.transactionId(), body.assertion());
        return ApiResponse.of("success");
    }

    @AuthorizedInService
    @PostMapping("/email/send")
    @Operation(operationId = "sendMembershipResumeApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable UUID id, @Valid @RequestBody ApprovalRequest body, HttpServletRequest request) {
        return ApiResponse.of(service.send(id, actor(request), body.transactionId()));
    }

    @AuthorizedInService
    @PostMapping("/email/verify")
    @Operation(operationId = "verifyMembershipResumeApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable UUID id, @Valid @RequestBody EmailRequest body, HttpServletRequest request) {
        service.verify(id, actor(request), body.transactionId(), body.code());
        return ApiResponse.of("success");
    }
}
