package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import com.mannschaft.app.billing.api.dto.BillingPaymentActionResponse;
import com.mannschaft.app.billing.api.dto.BillingPaymentActionResponse.PaymentActionDto;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.UUID;

/**
 * Billing Center PR6b-1 C群: 3DS payment-action の HTTP 入口（AC-48〜54/AC-60〜62/AC-70/AC-71・第8隊）。
 *
 * <pre>
 * GET /api/v1/me/billing/contracts/{contractId}/changes/{changeId}/payment-action
 * </pre>
 *
 * <p>change が {@code REQUIRES_ACTION} のときだけ 200 で {@code paymentAction} を返し、同時に
 * リダイレクト型 3DS の戻りが読む HttpOnly cookie（{@code billing_payment_action_state}・
 * {@code Path=/billing/payment-action/return}）を発行する（E3'）。それ以外は 409（{@code ENTITLEMENT_021}）
 * か 404（他スコープ・同一スコープの別 actor・E5'）で、いずれも clientSecret・cookie を一切返さない。</p>
 *
 * <p>Idempotency-Key は要求しない（副作用として権利や課金状態を進めない読み取り専用の都度取得であり、
 * PR6a/第7隊の耐久冪等台帳の対象外）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me/billing/contracts")
@Tag(name = "課金 - プラン変更", description = "Billing Center PR6b-1 3DS payment-action")
@RequiredArgsConstructor
public class BillingPlanChangePaymentActionController {

    private final BillingPaymentActionService paymentActionService;
    private final BillingPlanApprovalService planApproval;
    private final BillingPlanContinuationApprovalService continuation;
    private final BillingPlanUnknownOutcomeRecoveryService outcomeRecovery;
    private final PaymentApprovalRateLimit rateLimit;

    /** Stripeの実物だけを照合し、結果不明の同一試行に3DS情報を回収する。 */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "進行中の課金操作を照合して継続できるようにするため")
    @PostMapping("/{contractId}/changes/{changeId}/payment-action/recovery")
    @Operation(operationId = "recoverApprovedBillingPlanPaymentAction")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<BillingPlanUnknownOutcomeRecoveryService.RecoveryStatus>> recover(@PathVariable UUID contractId, @PathVariable UUID changeId,
                                                         HttpServletRequest servletRequest) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(servletRequest);
        rateLimit.check(servletRequest, actor);
        return ResponseEntity.ok(ApiResponse.of(outcomeRecovery.recover(actor, contractId, changeId)));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "本人の進行中プラン変更の3DS追加認証を取得可能にするため。Gate状態にかかわらず到達させる")
    @GetMapping("/{contractId}/changes/{changeId}/payment-action")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "保留請求書の支払い継続情報を取得",
            description = "change が REQUIRES_ACTION のとき、承認済みの同一 Stripe 請求書を照合し、"
                    + "追加認証の clientSecret または Stripe 上で再試行する URL を返す。")
    @SupportAccessDenied
    public ResponseEntity<ApiResponse<BillingPaymentActionResponse>> paymentAction(
            @PathVariable UUID contractId, @PathVariable UUID changeId,
            @RequestHeader(value = "X-Payment-Approval", required = false) UUID continuationId,
            HttpServletRequest servletRequest) {
        long actorId = SecurityUtils.getCurrentUserId();
        PaymentApprovalActor actor = PaymentApprovalActor.require(servletRequest);
        paymentActionService.validateAvailable(actorId, contractId, changeId);
        var attempt = planApproval.requireOwnedAttempt(actor, contractId, changeId, null, null);
        String approvedInvoice = null;
        if (!java.util.Objects.equals(attempt.getSessionHash(), actor.sessionHash())) {
            approvedInvoice = continuation.requireApproved(actor, contractId, changeId, continuationId).invoiceRef();
        }
        rateLimit.check(servletRequest, actor);
        if (!outcomeRecovery.verifyCurrent(actor, contractId, changeId)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var expected = continuation.resolve(actor, contractId, changeId);
        BillingPaymentActionService.Result result = paymentActionService.retrieve(actorId, contractId, changeId,
                attempt.getBillingCustomerId(), attempt.getStripeCustomerRef(), approvedInvoice, expected);

        ResponseCookie cookie = BillingReturnController.paymentActionCookie(
                result.cookieToken(), Duration.ofSeconds(result.cookieMaxAgeSeconds()));

        BillingPaymentActionResponse body = new BillingPaymentActionResponse(
                new PaymentActionDto(result.type(), result.clientSecret(), result.expiresAt(), result.hostedInvoiceUrl()));
        return ResponseEntity.status(HttpStatus.OK)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(ApiResponse.of(body));
    }
}
