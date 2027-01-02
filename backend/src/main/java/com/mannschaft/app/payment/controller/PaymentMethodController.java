package com.mannschaft.app.payment.controller;

import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.payment.dto.PaymentMethodConfirmRequest;
import com.mannschaft.app.payment.dto.PaymentMethodResponse;
import com.mannschaft.app.payment.dto.SetupIntentResponse;
import com.mannschaft.app.payment.service.MembershipCardApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 自分の継続課金用カードを登録する。カードの入力と認証はStripeで行う。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/payment-methods")
@Tag(name = "支払い方法（SetupIntent）")
@RequiredArgsConstructor
public class PaymentMethodController {
    private final MembershipCardApprovalService cards;
    private final PaymentApprovalService approvals;
    private final PaymentApprovalRateLimit rateLimit;

    @SelfScopedEndpoint("署名検証済みの本人とセッション、および本人のStripe Customerを承認に束縛する")
    @PostMapping("/setup-intent/approvals/prepare")
    @Operation(operationId = "prepareMembershipCardSetupApproval", summary = "カード登録の本人確認を準備する")
    public ApiResponse<Prepared> prepare(HttpServletRequest request) {
        PaymentApprovalActor actor = approvalActor(request);
        return ApiResponse.of(new Prepared(approvals.prepare(cards.binding(actor))));
    }

    @SelfScopedEndpoint("承認の本人とセッションに一致するパスキー確認だけを開始する")
    @PostMapping("/setup-intent/approvals/passkey/begin")
    @Operation(operationId = "beginMembershipCardSetupApprovalPasskey", summary = "カード登録のパスキー確認を開始する")
    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginPasskey(
            HttpServletRequest request, @Valid @RequestBody ApprovalId body) {
        PaymentApprovalActor actor = approvalActor(request);
        return approvals.beginPasskey(body.approvalId(), cards.binding(actor));
    }

    @SelfScopedEndpoint("承認の本人とセッションに一致するパスキーの応答だけを確認する")
    @PostMapping("/setup-intent/approvals/passkey/complete")
    @Operation(operationId = "completeMembershipCardSetupApprovalPasskey", summary = "カード登録のパスキー確認を完了する")
    public ApiResponse<String> completePasskey(HttpServletRequest request, @Valid @RequestBody Passkey body) {
        PaymentApprovalActor actor = approvalActor(request);
        approvals.completePasskey(body.approvalId(), cards.binding(actor), body.assertion());
        return ApiResponse.of("success");
    }

    @SelfScopedEndpoint("承認の本人とセッションを照合し、確認済みの本人メールにのみ送る")
    @PostMapping("/setup-intent/approvals/email/send")
    @Operation(operationId = "sendMembershipCardSetupApprovalEmailCode", summary = "カード登録の確認コードを登録メールに送る")
    public ApiResponse<MfaEmailSendResponse> sendEmail(
            HttpServletRequest request, @Valid @RequestBody ApprovalId body) {
        PaymentApprovalActor actor = approvalActor(request);
        return ApiResponse.of(approvals.sendEmail(body.approvalId(), cards.binding(actor)));
    }

    @SelfScopedEndpoint("承認の本人とセッション、および本人の登録メールに結び付くコードだけを照合する")
    @PostMapping("/setup-intent/approvals/email/verify")
    @Operation(operationId = "verifyMembershipCardSetupApprovalEmailCode", summary = "カード登録の確認コードを照合する")
    public ApiResponse<String> verifyEmail(HttpServletRequest request, @Valid @RequestBody EmailCode body) {
        PaymentApprovalActor actor = approvalActor(request);
        approvals.verifyEmail(body.approvalId(), cards.binding(actor), body.code());
        return ApiResponse.of("success");
    }

    @SelfScopedEndpoint("本人と現セッションが確認した承認だけを消費し、本人のStripe Customerの登録を開始する")
    @PostMapping("/setup-intent")
    @Operation(summary = "本人確認後にカード登録を開始する")
    public ResponseEntity<ApiResponse<SetupIntentResponse>> createSetupIntent(
            HttpServletRequest request,
            @RequestHeader(value = "Payment-Approval-Id", required = false) UUID approvalId) {
        var setup = cards.start(PaymentApprovalActor.require(request), approvalId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(SetupIntentResponse.builder()
                .setupIntentId(setup.setupIntentId())
                .clientSecret(setup.clientSecret())
                .status(setup.status())
                .build()));
    }

    @SelfScopedEndpoint("本人と承認時のセッションに一致する登録試行からだけ本人の既定カードを更新する")
    @PostMapping("/confirm")
    @Operation(summary = "Stripeで確認済みのカードを既定に設定する")
    public ApiResponse<PaymentMethodResponse> confirmPaymentMethod(
            HttpServletRequest request, @Valid @RequestBody PaymentMethodConfirmRequest body) {
        String paymentMethod = cards.confirm(PaymentApprovalActor.require(request), body.setupIntentId());
        return ApiResponse.of(PaymentMethodResponse.builder()
                .defaultPaymentMethod(paymentMethod)
                .saved(true)
                .build());
    }

    private PaymentApprovalActor approvalActor(HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        rateLimit.check(request, actor);
        return actor;
    }

    public record Prepared(UUID approvalId) {}
    public record ApprovalId(@NotNull UUID approvalId) {}
    public record Passkey(@NotNull UUID approvalId, @Valid @NotNull WebAuthnReauthenticateCompleteRequest assertion) {}
    public record EmailCode(@NotNull UUID approvalId, @NotBlank @Size(max = 12) String code) {}
}
