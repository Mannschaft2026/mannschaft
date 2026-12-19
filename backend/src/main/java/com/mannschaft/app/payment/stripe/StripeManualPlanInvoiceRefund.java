package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.RefundCreateParams;

import java.util.Objects;

/** 確認済みの元カード決済に対してだけ、正確な全額の返金を送る。 */
final class StripeManualPlanInvoiceRefund {
    StripePaymentProvider.ManualPlanInvoiceRefund submit(
            StripePaymentProvider.ManualPlanRefundTerms terms, String idempotencyKey) {
        if (terms == null || terms.operationId() == null || terms.amount() <= 0 || terms.currency() == null
                || !Objects.equals(idempotencyKey, "plan-invoice:" + terms.operationId() + ":refund")) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        try {
            var params = PaymentIntentRetrieveParams.builder().addExpand("latest_charge").build();
            var intent = PaymentIntent.retrieve(terms.intentRef(), params, null);
            var captured = CapturedCardSnapshot.from(terms.intentRef(), intent)
                    .filter(payment -> Objects.equals(terms.invoiceRef(), payment.invoice())
                            && Objects.equals(terms.customerRef(), payment.customer())
                            && Objects.equals(terms.paymentMethodRef(), payment.paymentMethod())
                            && terms.amount() == payment.amount()
                            && terms.currency().equalsIgnoreCase(payment.currency()))
                    .orElseThrow(() -> new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
            String originalCharge = intent.getLatestCharge();
            var refund = Refund.create(RefundCreateParams.builder().setCharge(originalCharge)
                    .setAmount(captured.amount()).putMetadata("billingOperationId", terms.operationId()).build(),
                    RequestOptions.builder().setIdempotencyKey(idempotencyKey).build());
            if (refund == null || refund.getId() == null || refund.getId().isBlank()
                    || !Objects.equals(refund.getCharge(), originalCharge)
                    || !Objects.equals(refund.getPaymentIntent(), captured.intent())
                    || !Objects.equals(refund.getAmount(), captured.amount())
                    || !captured.currency().equalsIgnoreCase(refund.getCurrency())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            return new StripePaymentProvider.ManualPlanInvoiceRefund(
                    refund.getId(), captured.intent(), captured.amount(), captured.currency(), refund.getStatus());
        } catch (StripeException error) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, error);
        }
    }
}
