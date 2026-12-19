package com.mannschaft.app.payment.stripe;

import com.stripe.model.PaymentIntent;
import java.util.Objects;
import java.util.Optional;

/** 一度の expand 読取結果だけで PI と実際の決済を検証する。 */
final class CapturedCardSnapshot {
    private CapturedCardSnapshot() { }
    static Optional<StripePaymentProvider.CapturedCardPayment> from(String requested, PaymentIntent intent) {
        if (intent == null || blank(requested) || !Objects.equals(requested, intent.getId())
                || !"succeeded".equals(intent.getStatus()) || blank(intent.getInvoice())
                || blank(intent.getCustomer()) || blank(intent.getPaymentMethod()) || blank(intent.getCurrency())
                || intent.getAmount() == null || intent.getAmount() <= 0
                || !Objects.equals(intent.getAmount(), intent.getAmountReceived())) return Optional.empty();
        var charge = intent.getLatestChargeObject();
        if (charge == null || blank(charge.getId()) || !Objects.equals(intent.getLatestCharge(), charge.getId())
                || !Objects.equals(intent.getId(), charge.getPaymentIntent())
                || !Objects.equals(intent.getInvoice(), charge.getInvoice())
                || !Objects.equals(intent.getCustomer(), charge.getCustomer())
                || !Objects.equals(intent.getPaymentMethod(), charge.getPaymentMethod())
                || !"succeeded".equals(charge.getStatus()) || !Boolean.TRUE.equals(charge.getPaid())
                || !Boolean.TRUE.equals(charge.getCaptured()) || !Objects.equals(intent.getAmount(), charge.getAmount())
                || !Objects.equals(intent.getAmount(), charge.getAmountCaptured())
                || charge.getCurrency() == null || !intent.getCurrency().equalsIgnoreCase(charge.getCurrency())
                || charge.getPaymentMethodDetails() == null
                || !"card".equals(charge.getPaymentMethodDetails().getType())
                || charge.getPaymentMethodDetails().getCard() == null) return Optional.empty();
        return Optional.of(new StripePaymentProvider.CapturedCardPayment(intent.getId(), intent.getInvoice(),
                intent.getCustomer(), intent.getPaymentMethod(), intent.getAmount(), intent.getCurrency()));
    }
    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
