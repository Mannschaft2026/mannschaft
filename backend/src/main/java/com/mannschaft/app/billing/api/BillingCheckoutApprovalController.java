package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** quote の認可と本人確認を各段階で再検証する。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/billing/checkout-sessions/approvals")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class BillingCheckoutApprovalController {
    private final BillingCheckoutApprovalService service;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit limit;

    public record PrepareRequest(@NotNull UUID quoteId) { }
    public record ApprovalRequest(@NotNull UUID quoteId, @NotNull UUID transactionId) { }
    public record PasskeyRequest(@NotNull UUID quoteId, @NotNull UUID transactionId,
                                 @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion) { }
    public record EmailRequest(@NotNull UUID quoteId, @NotNull UUID transactionId, @NotBlank String code) { }

    private PaymentApprovalActor actor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        limit.check(request, actor);
        return actor;
    }

    @PostMapping("/prepare")
    public ApiResponse<BillingCheckoutApprovalService.Prepared> prepare(@Valid @RequestBody PrepareRequest body,
                                                                          HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(service.prepare(actor.userId(), actor.sessionHash(), body.quoteId()));
    }

    @PostMapping("/passkey/begin")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(@Valid @RequestBody ApprovalRequest body,
                                                                  HttpServletRequest request) {
        var actor = actor(request);
        return approvals.beginPasskey(body.transactionId(), service.resolve(actor.userId(), actor.sessionHash(), body.quoteId()).binding());
    }

    @PostMapping("/passkey/complete")
    public ApiResponse<String> complete(@Valid @RequestBody PasskeyRequest body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.completePasskey(body.transactionId(), service.resolve(actor.userId(), actor.sessionHash(), body.quoteId()).binding(), body.assertion());
        return ApiResponse.of("OK");
    }

    @PostMapping("/email/send")
    public ApiResponse<MfaEmailSendResponse> send(@Valid @RequestBody ApprovalRequest body, HttpServletRequest request) {
        var actor = actor(request);
        return ApiResponse.of(approvals.sendEmail(body.transactionId(), service.resolve(actor.userId(), actor.sessionHash(), body.quoteId()).binding()));
    }

    @PostMapping("/email/verify")
    public ApiResponse<String> verify(@Valid @RequestBody EmailRequest body, HttpServletRequest request) {
        var actor = actor(request);
        approvals.verifyEmail(body.transactionId(), service.resolve(actor.userId(), actor.sessionHash(), body.quoteId()).binding(), body.code());
        return ApiResponse.of("OK");
    }
}
