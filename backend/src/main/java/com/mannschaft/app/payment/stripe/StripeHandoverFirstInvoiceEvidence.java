package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.param.InvoiceListParams;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Stripe が発行した引継ぎの初回請求書と実際のカード決済を照合する。
 * この照合は Stripe を読み取るだけで、課金額の事前固定や権利切替の代わりにはならない。
 */
final class StripeHandoverFirstInvoiceEvidence {
    static final String FIRST_INVOICE_MODE = "billingHandoverFirstInvoiceMode";
    static final String BACKDATED_MONTH = "backdated-month";
    private static final String AUTO_CHARGE = "charge_automatically";
    private static final String FIRST_INVOICE = "subscription_create";
    private static final String JPY = "jpy";

    private StripeHandoverFirstInvoiceEvidence() {
    }

    record Terms(String subscriptionId, String oldSubscriptionId, String customerId, String paymentMethodId,
                 String approvalId, String handoverId, String contractId, String productId, String monthlyPriceId,
                 long firstAmountJpy, long monthlyAmountJpy, long oldPeriodEnd, long nextPeriodStart,
                 Map<String, Long> taxAmounts, boolean taxInclusive) {
        Terms {
            if (List.of(subscriptionId, oldSubscriptionId, customerId, paymentMethodId, approvalId, handoverId, contractId,
                    productId, monthlyPriceId).stream().anyMatch(String::isBlank)
                    || oldSubscriptionId.equals(subscriptionId)
                    || firstAmountJpy <= 0 || monthlyAmountJpy <= 0 || oldPeriodEnd >= nextPeriodStart) {
                throw new IllegalArgumentException("引継ぎの初回請求の照合条件が不正です");
            }
            taxAmounts = Map.copyOf(taxAmounts);
        }

        Terms(String subscriptionId, String oldSubscriptionId, String customerId, String paymentMethodId,
              String approvalId, String handoverId, String contractId, String productId, String monthlyPriceId,
              long firstAmountJpy, long monthlyAmountJpy, long oldPeriodEnd, long nextPeriodStart,
              Map<String, Long> taxAmounts) {
            this(subscriptionId, oldSubscriptionId, customerId, paymentMethodId, approvalId, handoverId, contractId,
                    productId, monthlyPriceId, firstAmountJpy, monthlyAmountJpy, oldPeriodEnd, nextPeriodStart,
                    taxAmounts, true);
        }

        long unitAmountJpy(long grossAmountJpy) {
            return taxInclusive ? grossAmountJpy : grossAmountJpy - taxAmounts.values().stream().reduce(0L, Math::addExact);
        }
    }

    record VerifiedInvoice(String invoiceId, String paymentIntentId, long paidAt) {
    }

    private record InvoicePeriod(long start, boolean backdated) {
    }

    static Optional<VerifiedInvoice> read(Terms terms) {
        try {
            var oldSubscription = Subscription.retrieve(terms.oldSubscriptionId());
            require(terms.oldSubscriptionId().equals(oldSubscription.getId())
                    && "canceled".equals(oldSubscription.getStatus())
                    && Objects.equals(oldSubscription.getEndedAt(), terms.oldPeriodEnd())
                    && Objects.equals(oldSubscription.getCurrentPeriodEnd(), terms.oldPeriodEnd()));
            var subscription = Subscription.retrieve(terms.subscriptionId());
            require(terms.subscriptionId().equals(subscription.getId())
                    && terms.customerId().equals(subscription.getCustomer()));
            var params = InvoiceListParams.builder().setSubscription(terms.subscriptionId()).setLimit(100L).build();
            Invoice first = null;
            for (Invoice invoice : Invoice.list(params).autoPagingIterable()) {
                if (!FIRST_INVOICE.equals(invoice.getBillingReason())) {
                    continue;
                }
                require(first == null);
                first = invoice;
            }
            if (first == null) {
                return Optional.empty();
            }
            require(present(first.getId()));
            // ページ内の文書ではなく、Stripe に保存された初回請求の個別実物を再取得する。
            var invoice = Invoice.retrieve(first.getId());
            require(first.getId().equals(invoice.getId()) && present(invoice.getPaymentIntent())
                    && terms.customerId().equals(invoice.getCustomer())
                    && terms.subscriptionId().equals(invoice.getSubscription()));
            var intent = PaymentIntent.retrieve(invoice.getPaymentIntent());
            require(invoice.getPaymentIntent().equals(intent.getId()) && terms.customerId().equals(intent.getCustomer())
                    && invoice.getId().equals(intent.getInvoice()) && present(intent.getLatestCharge()));
            var charge = Charge.retrieve(intent.getLatestCharge());
            return Optional.of(requirePaidInvoice(terms, subscription, invoice, intent, charge));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    static VerifiedInvoice requirePaidInvoice(
            Terms terms, Subscription subscription, Invoice invoice, PaymentIntent intent, Charge charge) {
        var period = requireSubscription(terms, subscription);
        requireInvoice(terms, invoice, period);
        return verifyPayment(terms, invoice, intent, charge);
    }

    private static InvoicePeriod requireSubscription(Terms terms, Subscription subscription) {
        var metadata = subscription.getMetadata();
        require(terms.subscriptionId().equals(subscription.getId())
                && terms.customerId().equals(subscription.getCustomer())
                && terms.paymentMethodId().equals(subscription.getDefaultPaymentMethod())
                && subscription.getPendingSetupIntent() == null
                && AUTO_CHARGE.equals(subscription.getCollectionMethod())
                && metadata != null
                && terms.approvalId().equals(metadata.get("billingHandoverCardAttemptId"))
                && terms.handoverId().equals(metadata.get("handoverRequestId"))
                && terms.contractId().equals(metadata.get("billingContractId")));
        require(Objects.equals(subscription.getBillingCycleAnchor(), terms.nextPeriodStart()));
        var items = subscription.getItems();
        require(items != null && Boolean.FALSE.equals(items.getHasMore())
                && items.getData() != null && items.getData().size() == 1);
        var recurring = items.getData().getFirst();
        require(Objects.equals(recurring.getQuantity(), 1L));
        requireMonthlyPrice(terms, recurring.getPrice());
        var rates = subscription.getDefaultTaxRates();
        var rateIds = rates == null ? List.<String>of() : rates.stream().map(rate -> rate.getId()).distinct().toList();
        require(rateIds.size() == terms.taxAmounts().size() && terms.taxAmounts().keySet().containsAll(rateIds));

        var currentStart = subscription.getCurrentPeriodStart();
        var currentEnd = subscription.getCurrentPeriodEnd();
        boolean active = "active".equals(subscription.getStatus());
        boolean renewedPeriod = active && currentStart != null && currentEnd != null
                && currentStart >= terms.nextPeriodStart() && currentEnd > currentStart;
        String mode = metadata.get(FIRST_INVOICE_MODE);
        if (BACKDATED_MONTH.equals(mode)) {
            boolean initialPeriod = active && currentStart != null && currentStart >= terms.oldPeriodEnd()
                    && currentStart < terms.nextPeriodStart() && Objects.equals(currentEnd, terms.nextPeriodStart());
            require(terms.firstAmountJpy() == terms.monthlyAmountJpy()
                    && Objects.equals(subscription.getStartDate(), terms.oldPeriodEnd())
                    && subscription.getTrialStart() == null && subscription.getTrialEnd() == null
                    && (initialPeriod || renewedPeriod));
            return new InvoicePeriod(terms.oldPeriodEnd(), true);
        }
        // 過去に記録された trial 方式の決済証拠も回収する。新規送信では backdated 方式だけを使う。
        var trialStart = subscription.getTrialStart();
        boolean initialTrial = "trialing".equals(subscription.getStatus()) && Objects.equals(currentStart, trialStart)
                && Objects.equals(currentEnd, terms.nextPeriodStart());
        require(mode == null && trialStart != null && terms.oldPeriodEnd() <= trialStart
                && trialStart < terms.nextPeriodStart() && Objects.equals(subscription.getTrialEnd(), terms.nextPeriodStart())
                && (initialTrial || renewedPeriod));
        return new InvoicePeriod(trialStart, false);
    }

    private static void requireInvoice(Terms terms, Invoice invoice, InvoicePeriod period) {
        long amount = terms.firstAmountJpy();
        long unitAmount = terms.unitAmountJpy(amount);
        require(present(invoice.getId()) && present(invoice.getInvoicePdf()) && present(invoice.getNumber())
                && terms.subscriptionId().equals(invoice.getSubscription())
                && terms.customerId().equals(invoice.getCustomer())
                && FIRST_INVOICE.equals(invoice.getBillingReason()) && AUTO_CHARGE.equals(invoice.getCollectionMethod())
                && "paid".equals(invoice.getStatus()) && Boolean.FALSE.equals(invoice.getPaidOutOfBand())
                && JPY.equals(invoice.getCurrency())
                && Objects.equals(invoice.getStartingBalance(), 0L) && Objects.equals(invoice.getEndingBalance(), 0L)
                && Objects.equals(invoice.getPrePaymentCreditNotesAmount(), 0L)
                && Objects.equals(invoice.getPostPaymentCreditNotesAmount(), 0L)
                && Objects.equals(invoice.getAmountRemaining(), 0L) && Objects.equals(invoice.getAmountDue(), amount)
                && Objects.equals(invoice.getAmountPaid(), amount) && Objects.equals(invoice.getTotal(), amount)
                && Objects.equals(invoice.getSubtotal(), unitAmount)
                && (invoice.getDefaultPaymentMethod() == null
                        || terms.paymentMethodId().equals(invoice.getDefaultPaymentMethod())));
        var transitions = invoice.getStatusTransitions();
        require(transitions != null && transitions.getFinalizedAt() != null && transitions.getPaidAt() != null
                && transitions.getFinalizedAt() >= period.start()
                && transitions.getPaidAt() >= transitions.getFinalizedAt()
                && transitions.getPaidAt() < terms.nextPeriodStart());
        var lines = invoice.getLines();
        if (period.backdated()) {
            require(lines != null && Boolean.FALSE.equals(lines.getHasMore())
                    && lines.getData() != null && lines.getData().size() == 1);
            var line = lines.getData().getFirst();
            requireMatchingPeriod(terms, period.start(), line);
            require("invoiceitem".equals(line.getType()) && Boolean.TRUE.equals(line.getProration())
                    && Objects.equals(line.getAmount(), unitAmount));
            requireMonthlyPrice(terms, line.getPrice());
            requireTaxes(terms, invoice, line, null);
            return;
        }
        require(lines != null && Boolean.FALSE.equals(lines.getHasMore())
                && lines.getData() != null && lines.getData().size() == 2);

        InvoiceLineItem initial = null;
        InvoiceLineItem recurring = null;
        for (var line : lines.getData()) {
            requireMatchingPeriod(terms, period.start(), line);
            require(Boolean.FALSE.equals(line.getProration()));
            if ("invoiceitem".equals(line.getType()) && initial == null) {
                initial = line;
            } else if ("subscription".equals(line.getType()) && recurring == null) {
                recurring = line;
            } else {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
        }
        require(initial != null && recurring != null
                && Objects.equals(initial.getAmount(), unitAmount) && Objects.equals(recurring.getAmount(), 0L));
        requirePrice(initial.getPrice(), terms, unitAmount);
        require(initial.getPrice().getRecurring() == null && "one_time".equals(initial.getPrice().getType()));
        requireMonthlyPrice(terms, recurring.getPrice());
        requireTaxes(terms, invoice, initial, recurring);
    }

    private static void requireMatchingPeriod(Terms terms, long start, InvoiceLineItem line) {
        require(terms.subscriptionId().equals(line.getSubscription()) && JPY.equals(line.getCurrency())
                && Objects.equals(line.getQuantity(), 1L) && line.getPeriod() != null
                && Objects.equals(line.getPeriod().getStart(), start)
                && Objects.equals(line.getPeriod().getEnd(), terms.nextPeriodStart()));
    }

    private static void requireTaxes(Terms terms, Invoice invoice, InvoiceLineItem initial, InvoiceLineItem recurring) {
        var invoiceTaxes = new HashMap<String, Long>();
        var initialTaxes = new HashMap<String, Long>();
        require(invoice.getTotalTaxAmounts() != null && initial.getTaxAmounts() != null);
        for (var tax : invoice.getTotalTaxAmounts()) {
            addTax(invoiceTaxes, tax.getTaxRate(), tax.getAmount(), tax.getInclusive(), terms.taxInclusive());
        }
        for (var tax : initial.getTaxAmounts()) {
            addTax(initialTaxes, tax.getTaxRate(), tax.getAmount(), tax.getInclusive(), terms.taxInclusive());
        }
        if (recurring != null) {
            require(recurring.getTaxAmounts() != null);
            for (var tax : recurring.getTaxAmounts()) {
                require(Objects.equals(tax.getAmount(), 0L) && Objects.equals(tax.getInclusive(), terms.taxInclusive())
                        && terms.taxAmounts().containsKey(tax.getTaxRate()));
            }
        }
        var approvedTaxes = new HashMap<>(terms.taxAmounts());
        approvedTaxes.values().removeIf(amount -> amount == 0L);
        require(invoiceTaxes.equals(approvedTaxes) && initialTaxes.equals(approvedTaxes));
        long taxJpy = invoiceTaxes.values().stream().mapToLong(Long::longValue).sum();
        require(taxJpy <= terms.firstAmountJpy()
                && Objects.equals(invoice.getTotalExcludingTax(), terms.firstAmountJpy() - taxJpy));
    }

    private static void addTax(Map<String, Long> taxes, String rateId, Long amount,
                               Boolean inclusive, boolean expectedInclusive) {
        require(present(rateId) && amount != null && amount >= 0 && Objects.equals(inclusive, expectedInclusive));
        if (amount > 0) {
            taxes.merge(rateId, amount, Math::addExact);
        }
    }

    private static void requireMonthlyPrice(Terms terms, Price price) {
        requirePrice(price, terms, terms.unitAmountJpy(terms.monthlyAmountJpy()));
        require(terms.monthlyPriceId().equals(price.getId())
                && price.getRecurring() != null && "month".equals(price.getRecurring().getInterval())
                && Objects.equals(price.getRecurring().getIntervalCount(), 1L));
    }

    private static void requirePrice(Price price, Terms terms, long amountJpy) {
        require(price != null && present(price.getId()) && terms.productId().equals(price.getProduct())
                && JPY.equals(price.getCurrency()) && Objects.equals(price.getUnitAmount(), amountJpy)
                && (terms.taxInclusive() ? "inclusive" : "exclusive").equals(price.getTaxBehavior()));
    }

    private static VerifiedInvoice verifyPayment(Terms terms, Invoice invoice, PaymentIntent intent, Charge charge) {
        long amount = terms.firstAmountJpy();
        require(present(intent.getId()) && present(charge.getId())
                && intent.getId().equals(invoice.getPaymentIntent()) && invoice.getId().equals(intent.getInvoice())
                && charge.getId().equals(invoice.getCharge()) && charge.getId().equals(intent.getLatestCharge())
                && intent.getId().equals(charge.getPaymentIntent()) && invoice.getId().equals(charge.getInvoice())
                && terms.customerId().equals(intent.getCustomer()) && terms.customerId().equals(charge.getCustomer())
                && terms.paymentMethodId().equals(intent.getPaymentMethod())
                && terms.paymentMethodId().equals(charge.getPaymentMethod())
                && "succeeded".equals(intent.getStatus()) && "succeeded".equals(charge.getStatus())
                && JPY.equals(intent.getCurrency()) && JPY.equals(charge.getCurrency())
                && Objects.equals(intent.getAmount(), amount) && Objects.equals(intent.getAmountReceived(), amount)
                && Objects.equals(charge.getAmount(), amount) && Objects.equals(charge.getAmountCaptured(), amount)
                && Boolean.TRUE.equals(charge.getCaptured()) && Boolean.TRUE.equals(charge.getPaid())
                && Boolean.FALSE.equals(charge.getRefunded()) && Objects.equals(charge.getAmountRefunded(), 0L)
                && Boolean.FALSE.equals(charge.getDisputed()) && charge.getPaymentMethodDetails() != null
                && "card".equals(charge.getPaymentMethodDetails().getType()));
        return new VerifiedInvoice(invoice.getId(), intent.getId(), invoice.getStatusTransitions().getPaidAt());
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static void require(boolean assertion) {
        if (!assertion) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }
}
