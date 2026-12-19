package com.mannschaft.app.payment.stripe;

/** 未接続の2A段階制御。呼出前の永続 claim と結果不明の照合は呼出側で必要。 */
final class ManualPlanInvoiceAdapter {
    interface StripeIo {
        String createDraft(ApprovedPlanInvoiceVerifier.Terms terms, String key);
        void addLine(String invoiceId, ApprovedPlanInvoiceVerifier.Terms terms,
                     ApprovedPlanInvoiceVerifier.Line line, int index, String key);
        ApprovedPlanInvoiceVerifier.Finalized finalizeInvoice(String invoiceId, String key);
        void pay(String invoiceId, ApprovedPlanInvoiceVerifier.Terms terms, String key);
    }
    private final StripeIo stripe;
    ManualPlanInvoiceAdapter(StripeIo stripe) { this.stripe = java.util.Objects.requireNonNull(stripe); }
    void execute(ApprovedPlanInvoiceVerifier.Terms terms) {
        if (terms == null || terms.operation() == null || !terms.operation().matches("[A-Za-z0-9-]{1,80}")
                || terms.lines() == null || terms.lines().isEmpty()) throw new IllegalArgumentException("invalid approved operation");
        String prefix = "plan-invoice:" + terms.operation() + ":";
        String invoice = stripe.createDraft(terms, prefix + "create");
        if (invoice == null || invoice.isBlank()) throw new IllegalStateException("invoice missing");
        for (int i = 0; i < terms.lines().size(); i++) {
            stripe.addLine(invoice, terms, terms.lines().get(i), i, prefix + "line:" + i);
        }
        var observed = stripe.finalizeInvoice(invoice, prefix + "finalize");
        if (!ApprovedPlanInvoiceVerifier.matches(terms, observed)) throw new IllegalStateException("finalized invoice mismatch");
        stripe.pay(invoice, terms, prefix + "pay");
    }
}
