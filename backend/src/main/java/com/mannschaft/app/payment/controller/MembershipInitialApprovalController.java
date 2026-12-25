package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.payment.service.MembershipInitialApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequestMapping("/api/v1/payment-items/{itemId}/subscribe/approvals")
public class MembershipInitialApprovalController {
    private final MembershipInitialApprovalService service;
    private final PaymentApprovalRateLimit rateLimit;
    public record Prepare(@NotNull Long beneficiaryUserId, @Min(1) @Max(28) Short billingAnchorDay) { }
    public record Challenge(@NotNull Long beneficiaryUserId, @Min(1) @Max(28) Short billingAnchorDay,
                            @NotNull UUID transactionId) { }
    public record Passkey(@NotNull Long beneficiaryUserId, @Min(1) @Max(28) Short billingAnchorDay,
                          @NotNull UUID transactionId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) { }
    public record Email(@NotNull Long beneficiaryUserId, @Min(1) @Max(28) Short billingAnchorDay,
                        @NotNull UUID transactionId, @NotBlank String code) { }
    private PaymentApprovalActor actor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }
    @AuthorizedInService @PostMapping("/prepare")
    @Operation(operationId = "prepareMembershipInitialApproval")
    public ApiResponse<MembershipInitialApprovalService.Prepared> prepare(@PathVariable Long itemId,
            @Valid @RequestBody Prepare body, HttpServletRequest request) {
        return ApiResponse.of(service.prepare(itemId, body.beneficiaryUserId(), body.billingAnchorDay(), actor(request)));
    }
    @AuthorizedInService @PostMapping("/passkey/begin")
    @Operation(operationId = "beginMembershipInitialApprovalPasskey")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@PathVariable Long itemId,
            @Valid @RequestBody Challenge body, HttpServletRequest request) {
        return service.begin(itemId, body.beneficiaryUserId(), body.billingAnchorDay(), actor(request), body.transactionId());
    }
    @AuthorizedInService @PostMapping("/passkey/complete")
    @Operation(operationId = "completeMembershipInitialApprovalPasskey")
    public ApiResponse<String> complete(@PathVariable Long itemId, @Valid @RequestBody Passkey body, HttpServletRequest request) {
        service.complete(itemId, body.beneficiaryUserId(), body.billingAnchorDay(), actor(request), body.transactionId(), body.assertion());
        return ApiResponse.of("success");
    }
    @AuthorizedInService @PostMapping("/email/send")
    @Operation(operationId = "sendMembershipInitialApprovalEmailCode")
    public ApiResponse<MfaEmailSendResponse> send(@PathVariable Long itemId, @Valid @RequestBody Challenge body, HttpServletRequest request) {
        return ApiResponse.of(service.send(itemId, body.beneficiaryUserId(), body.billingAnchorDay(), actor(request), body.transactionId()));
    }
    @AuthorizedInService @PostMapping("/email/verify")
    @Operation(operationId = "verifyMembershipInitialApprovalEmailCode")
    public ApiResponse<String> verify(@PathVariable Long itemId, @Valid @RequestBody Email body, HttpServletRequest request) {
        service.verify(itemId, body.beneficiaryUserId(), body.billingAnchorDay(), actor(request), body.transactionId(), body.code());
        return ApiResponse.of("success");
    }
}
