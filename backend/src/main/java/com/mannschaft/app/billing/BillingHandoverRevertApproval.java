package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ApprovalBinding;
import com.mannschaft.app.auth.service.PaymentApprovalStore.Binding;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ZeroAmountBinding;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote;
import java.time.Instant;
import java.util.UUID;

/** 利用者が旧契約の継続を明示した際に照合する次回請求条件。 */
public record BillingHandoverRevertApproval(UUID id, PaymentApprovalActor actor,
        BillingPayerHandoverTxService.RevertContext context, CancelResumeQuote quote, Instant nextChargeAt) {

    public static BusinessException required() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }

    public ApprovalBinding binding(EntitlementScopeKind kind, Long scopeId, UUID requestId) {
        String scope = kind.name() + ":" + scopeId;
        String contents = context + "\n" + quoteContents(quote, nextChargeAt);
        String operation = "BILLING_HANDOVER_FAILED_REVERT";
        if (quote.amountDue() == 0) {
            return new ZeroAmountBinding(actor.userId().toString(), actor.sessionHash(), operation, scope,
                    requestId.toString(), quote.currency(), contents, quote.paymentMethodId());
        }
        return new Binding(actor.userId().toString(), actor.sessionHash(), operation, scope,
                requestId.toString(), quote.amountDue(), quote.currency(), contents, quote.paymentMethodId());
    }

    static String quoteContents(CancelResumeQuote quote, Instant nextChargeAt) {
        return nextChargeAt + "\n" + quote;
    }
}
