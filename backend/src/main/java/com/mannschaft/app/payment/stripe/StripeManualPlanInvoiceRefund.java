package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;

import java.util.Objects;
import java.util.Optional;

/** 確認済みの元カード決済に対してだけ、正確な全額の返金を送る。 */
final class StripeManualPlanInvoiceRefund {
    StripePaymentProvider.ManualPlanInvoiceRefund submit(
            StripePaymentProvider.ManualPlanRefundTerms terms, String idempotencyKey) {
        if (terms == null || terms.operationId() == null || terms.amount() <= 0 || terms.currency() == null
                || !Objects.equals(idempotencyKey, "plan-invoice:" + terms.operationId() + ":refund")) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            var original = originalCharge(terms);
            var refund = Refund.create(RefundCreateParams.builder().setCharge(original)
                    .setAmount(terms.amount()).putMetadata("billingOperationId", terms.operationId()).build(),
                    RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            return verify(terms, original, refund);
        } catch (StripeException error) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, error);
        }
    }

    /** 結果不明後の回収は元の Charge の Stripe 履歴を読むだけに限定する。 */
    Optional<StripePaymentProvider.ManualPlanInvoiceRefund> find(StripePaymentProvider.ManualPlanRefundTerms terms) {
        if (terms == null || terms.operationId() == null || terms.amount() <= 0 || terms.currency() == null) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            String original = originalCharge(terms);
            var refunds = Refund.list(RefundListParams.builder().setCharge(original).setLimit(100L).build());
            StripePaymentProvider.ManualPlanInvoiceRefund matching = null;
            for (var refund : refunds.autoPagingIterable()) {
                if (refund.getMetadata() == null
                        || !terms.operationId().equals(refund.getMetadata().get("billingOperationId"))) continue;
                var evidence = verify(terms, original, refund);
                if (matching != null && !matching.refundRef().equals(evidence.refundRef())) {
                    throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                }
                matching = evidence;
            }
            return Optional.ofNullable(matching);
        } catch (StripeException error) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, error);
        }
    }

    private String originalCharge(StripePaymentProvider.ManualPlanRefundTerms terms) throws StripeException {
        var params = PaymentIntentRetrieveParams.builder().addExpand("latest_charge").build();
        var intent = PaymentIntent.retrieve(terms.intentRef(), params, null);
        CapturedCardSnapshot.from(terms.intentRef(), intent)
                .filter(payment -> Objects.equals(terms.invoiceRef(), payment.invoice())
                        && Objects.equals(terms.customerRef(), payment.customer())
                        && Objects.equals(terms.paymentMethodRef(), payment.paymentMethod())
                        && terms.amount() == payment.amount()
                        && terms.currency().equalsIgnoreCase(payment.currency()))
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
        return intent.getLatestCharge();
    }

    private StripePaymentProvider.ManualPlanInvoiceRefund verify(StripePaymentProvider.ManualPlanRefundTerms terms,
            String original, Refund refund) {
        if (refund == null || refund.getId() == null || refund.getId().isBlank()
                || !Objects.equals(refund.getCharge(), original)
                || !Objects.equals(refund.getPaymentIntent(), terms.intentRef())
                || !Objects.equals(refund.getAmount(), terms.amount())
                || !terms.currency().equalsIgnoreCase(refund.getCurrency())) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return new StripePaymentProvider.ManualPlanInvoiceRefund(
                refund.getId(), terms.intentRef(), terms.amount(), refund.getCurrency(), refund.getStatus());
    }
}
