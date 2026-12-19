package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceItem;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceFinalizeInvoiceParams;
import com.stripe.param.InvoiceItemCreateParams;
import com.stripe.param.InvoicePayParams;
import com.stripe.param.common.EmptyParam;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.time.Clock;
import java.time.Instant;

/** 承認済み差額の手動Invoice。永続試行と入金・切替を照合する呼出元で使用する。 */
final class StripeManualPlanInvoiceIo implements ManualPlanInvoiceAdapter.StripeIo {
    static final String OPERATION = "billingOperationId";
    static final String CONTRACT = "billingContractId";
    static final String SUBSCRIPTION = StripePaymentProvider.BILLING_MANUAL_INVOICE_SUBSCRIPTION_METADATA;
    private static final String LINE_INDEX = "billingApprovedLineIndex";

    @Override
    public String createDraft(ApprovedPlanInvoiceVerifier.Terms terms, String key) {
        var request = InvoiceCreateParams.builder()
                .setCustomer(terms.customer())
                .setCurrency(terms.currency())
                .setDefaultPaymentMethod(terms.paymentMethod())
                .setAutoAdvance(false)
                .setCollectionMethod(InvoiceCreateParams.CollectionMethod.CHARGE_AUTOMATICALLY)
                .setPendingInvoiceItemsBehavior(InvoiceCreateParams.PendingInvoiceItemsBehavior.EXCLUDE)
                .setAutomaticTax(InvoiceCreateParams.AutomaticTax.builder().setEnabled(false).build())
                .setDiscounts(EmptyParam.EMPTY)
                .setPaymentSettings(InvoiceCreateParams.PaymentSettings.builder()
                        .addPaymentMethodType(InvoiceCreateParams.PaymentSettings.PaymentMethodType.CARD)
                        .build())
                .putMetadata(OPERATION, terms.operation())
                .putMetadata(CONTRACT, terms.contract())
                .putMetadata(SUBSCRIPTION, terms.subscription())
                .build();
        try {
            return Invoice.create(request, options(key)).getId();
        } catch (StripeException e) {
            throw stripeFailure(e);
        }
    }

    @Override
    public void addLine(String invoiceId, ApprovedPlanInvoiceVerifier.Terms terms,
            ApprovedPlanInvoiceVerifier.Line line, int index, String key) {
        var request = InvoiceItemCreateParams.builder().setInvoice(invoiceId).setCustomer(terms.customer())
                .setCurrency(line.currency()).setAmount(line.amount()).setDescription(line.description())
                .setDiscountable(!line.discounts().isEmpty())
                .putMetadata(LINE_INDEX, Integer.toString(index));
        line.taxes().forEach(tax -> request.addTaxRate(tax.rateId()));
        line.discounts().forEach(discount -> request.addDiscount(InvoiceItemCreateParams.Discount.builder()
                .setDiscount(discount.discountId()).build()));
        try {
            InvoiceItem.create(request.build(), options(key));
        } catch (StripeException e) {
            throw stripeFailure(e);
        }
    }

    @Override
    public ApprovedPlanInvoiceVerifier.Finalized finalizeInvoice(String invoiceId, String key) {
        try {
            Invoice current = Invoice.retrieve(invoiceId);
            requireInvoice(current, invoiceId);
            if ("draft".equals(current.getStatus())) {
                Customer customer = Customer.retrieve(current.getCustomer());
                if (customer == null || !Objects.equals(customer.getId(), current.getCustomer())
                        || !Objects.equals(customer.getBalance(), 0L) || Boolean.TRUE.equals(customer.getDeleted())) {
                    throw new IllegalStateException("invoice customer balance is not eligible");
                }
                current = current.finalizeInvoice(
                        InvoiceFinalizeInvoiceParams.builder().setAutoAdvance(false).build(), options(key));
            }
            return readFinalized(current, invoiceId);
        } catch (StripeException e) {
            throw stripeFailure(e);
        }
    }

    @Override
    public void pay(String invoiceId, String paymentIntentId, ApprovedPlanInvoiceVerifier.Terms approved, String key) {
        try {
            Invoice current = Invoice.retrieve(invoiceId);
            var observed = readFinalized(current, invoiceId);
            if (paymentIntentId == null || paymentIntentId.isBlank()
                    || !paymentIntentId.equals(observed.paymentIntentId())
                    || !ApprovedPlanInvoiceVerifier.matches(approved, observed)) {
                throw new IllegalStateException("approved invoice changed before payment");
            }
            current.pay(InvoicePayParams.builder()
                    .setPaymentMethod(approved.paymentMethod()).setOffSession(false)
                    .build(), options(key));
        } catch (StripeException e) {
            throw stripeFailure(e);
        }
    }

    Optional<StripePaymentProvider.ManualPlanInvoiceAction> findAction(String invoiceId, String intentId,
            ApprovedPlanInvoiceVerifier.Terms approved, Instant expiresAt, Clock clock) {
        if (expiresAt == null || !clock.instant().isBefore(expiresAt) || invoiceId == null || invoiceId.isBlank()
                || intentId == null || intentId.isBlank() || !"jpy".equals(approved.currency())) return Optional.empty();
        try {
            var observed = readFinalized(Invoice.retrieve(invoiceId), invoiceId);
            if (!intentId.equals(observed.paymentIntentId()) || !ApprovedPlanInvoiceVerifier.matches(approved, observed)) {
                return Optional.empty();
            }
            PaymentIntent intent = PaymentIntent.retrieve(intentId);
            if (!matchesAction(intent, invoiceId, intentId, approved) || !clock.instant().isBefore(expiresAt)) {
                return Optional.empty();
            }
            return Optional.of(new StripePaymentProvider.ManualPlanInvoiceAction(intent.getClientSecret(), expiresAt));
        } catch (IllegalStateException changedInvoice) {
            return Optional.empty();
        } catch (StripeException e) {
            // Stripe の応答や例外に含まれ得る client secret を伝播させない。
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }

    private boolean matchesAction(PaymentIntent intent, String invoiceId, String intentId,
            ApprovedPlanInvoiceVerifier.Terms approved) {
        if (intent == null || !intentId.equals(intent.getId()) || !invoiceId.equals(intent.getInvoice())
                || !approved.customer().equals(intent.getCustomer()) || !approved.paymentMethod().equals(intent.getPaymentMethod())
                || !Objects.equals(approved.gross(), intent.getAmount()) || !Objects.equals(0L, intent.getAmountReceived())
                || !"jpy".equals(intent.getCurrency()) || !"requires_action".equals(intent.getStatus())
                || !List.of("card").equals(intent.getPaymentMethodTypes()) || intent.getNextAction() == null) return false;
        String actionType = intent.getNextAction().getType();
        String prefix = intentId + "_secret_";
        String secret = intent.getClientSecret();
        return ("use_stripe_sdk".equals(actionType) || "redirect_to_url".equals(actionType))
                && secret != null && secret.startsWith(prefix) && !secret.substring(prefix.length()).isBlank();
    }

    private ApprovedPlanInvoiceVerifier.Finalized readFinalized(Invoice invoice, String invoiceId) {
        requireInvoice(invoice, invoiceId);
        if (!"open".equals(invoice.getStatus()) || invoice.getLines() == null
                || !Objects.equals(invoice.getAmountPaid(), 0L)
                || !Objects.equals(invoice.getAmountDue(), invoice.getTotal())
                || !Objects.equals(invoice.getAmountRemaining(), invoice.getTotal())
                || !Objects.equals(invoice.getStartingBalance(), 0L)
                || !"manual".equals(invoice.getBillingReason()) || invoice.getSubscription() != null
                || invoice.getTotalTaxAmounts() == null || invoice.getMetadata() == null) {
            throw new IllegalStateException("manual invoice is not payable");
        }
        var metadata = invoice.getMetadata();
        long tax = invoice.getTotalTaxAmounts().stream().mapToLong(amount -> amount.getAmount()).sum();
        var indexed = new ArrayList<IndexedLine>();
        for (var line : invoice.getLines().autoPagingIterable()) {
            var lineMetadata = line.getMetadata();
            String index = lineMetadata == null ? null : lineMetadata.get(LINE_INDEX);
            if (index == null || !index.matches("[0-9]{1,4}")) {
                throw new IllegalStateException("unapproved manual invoice line");
            }
            indexed.add(new IndexedLine(Integer.parseInt(index), readLine(line)));
        }
        indexed.sort(Comparator.comparingInt(IndexedLine::index));
        for (int index = 0; index < indexed.size(); index++) {
            if (indexed.get(index).index() != index) throw new IllegalStateException("manual invoice line sequence changed");
        }
        var terms = new ApprovedPlanInvoiceVerifier.Terms(metadata.get(OPERATION), metadata.get(CONTRACT),
                invoice.getCustomer(), metadata.get(SUBSCRIPTION), invoice.getDefaultPaymentMethod(),
                invoice.getCurrency(), invoice.getTotal(), invoice.getTotalExcludingTax(), tax,
                indexed.stream().map(IndexedLine::line).toList());
        return new ApprovedPlanInvoiceVerifier.Finalized(invoiceId, invoice.getPaymentIntent(),
                invoice.getStatus(), true, terms);
    }

    private ApprovedPlanInvoiceVerifier.Line readLine(InvoiceLineItem line) {
        List<ApprovedPlanInvoiceVerifier.Tax> taxes = line.getTaxAmounts() == null ? List.of()
                : line.getTaxAmounts().stream()
                        .map(tax -> new ApprovedPlanInvoiceVerifier.Tax(tax.getTaxRate(), tax.getAmount(),
                                Objects.requireNonNull(tax.getInclusive())))
                        .sorted(Comparator.comparing(ApprovedPlanInvoiceVerifier.Tax::toString)).toList();
        List<ApprovedPlanInvoiceVerifier.Discount> discounts = line.getDiscountAmounts() == null ? List.of()
                : line.getDiscountAmounts().stream().map(discount ->
                        new ApprovedPlanInvoiceVerifier.Discount(discount.getDiscount(), discount.getAmount()))
                        .sorted(Comparator.comparing(ApprovedPlanInvoiceVerifier.Discount::toString)).toList();
        long tax = taxes.stream().mapToLong(ApprovedPlanInvoiceVerifier.Tax::amount).sum();
        return new ApprovedPlanInvoiceVerifier.Line(line.getDescription(), line.getAmount(), line.getAmountExcludingTax(),
                tax, line.getCurrency(), taxes, discounts);
    }

    private void requireInvoice(Invoice invoice, String invoiceId) {
        if (invoice == null || !Objects.equals(invoice.getId(), invoiceId)
                || !Boolean.FALSE.equals(invoice.getAutoAdvance())
                || !"charge_automatically".equals(invoice.getCollectionMethod())) {
            throw new IllegalStateException("unexpected Stripe invoice");
        }
    }

    private RequestOptions options(String key) {
        return RequestOptions.builder().setIdempotencyKey(key).build();
    }

    private BusinessException stripeFailure(StripeException error) {
        return new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, error);
    }

    private record IndexedLine(int index, ApprovedPlanInvoiceVerifier.Line line) { }
}
