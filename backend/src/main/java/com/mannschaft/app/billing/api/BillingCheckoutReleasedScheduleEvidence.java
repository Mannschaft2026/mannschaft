package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 解放後の継続予約を、保存済み条件とStripeに残る歴史・現行入金の両方に照合する。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutReleasedScheduleEvidence {
    private final BillingApprovedCheckoutStripeGateway stripe;
    @Qualifier("wallClock") private final Clock clock;

    record PaidWindow(Instant start, Instant end) { }

    record Released(BillingCheckoutSubscriptionBindingService.Evidence binding, PaidWindow current) { }

    Released verify(BillingCheckoutAttemptTransactionService.ScheduleDispatch dispatch, String scheduleId,
                    String subscriptionId, Long releasedAt, String requiredInvoiceId) throws StripeException {
        var terms = dispatch.terms();
        Instant firstEnd = nextMonth(terms.nextStart());
        if (subscriptionId == null || subscriptionId.isBlank() || !Objects.equals(releasedAt, firstEnd.getEpochSecond())) {
            throw retry();
        }
        var sub = stripe.retrieveSubscription(subscriptionId);
        if (sub == null || !subscriptionId.equals(sub.getId()) || !"active".equals(sub.getStatus())
                || sub.getSchedule() != null || !Objects.equals(dispatch.livemode(), sub.getLivemode())
                || !terms.customer().equals(sub.getCustomer()) || sub.getCurrentPeriodStart() == null
                || sub.getCurrentPeriodEnd() == null || sub.getLatestInvoice() == null
                || (requiredInvoiceId != null && !requiredInvoiceId.equals(sub.getLatestInvoice()))
                || !dispatch.paymentMethod().equals(sub.getDefaultPaymentMethod())
                || !BillingApprovedCheckoutStripeGateway.metadataOf(terms).equals(sub.getMetadata())
                || sub.getItems() == null || !Boolean.FALSE.equals(sub.getItems().getHasMore())
                || sub.getItems().getData() == null || sub.getItems().getData().size() != 1) throw retry();
        var item = sub.getItems().getData().getFirst();
        BillingApprovedCheckoutStripeGateway.requireApprovedSubscriptionCollection(sub, item);
        if (item.getPrice() == null || !terms.price().equals(item.getPrice().getId())
                || !Objects.equals(1L, item.getQuantity()) || item.getTaxRates() == null || item.getTaxRates().size() != 1
                || !terms.taxRate().equals(item.getTaxRates().getFirst().getId())) throw retry();

        Instant currentStart = Instant.ofEpochSecond(sub.getCurrentPeriodStart());
        Instant currentEnd = Instant.ofEpochSecond(sub.getCurrentPeriodEnd());
        requireCurrentWindow(firstEnd, currentStart, currentEnd);
        var candidates = stripe.listRenewalInvoices(terms.customer(), subscriptionId);
        var first = candidates.stream().filter(invoice -> "subscription_create".equals(invoice.getBillingReason())).toList();
        long currentInvoices = candidates.stream().filter(invoice -> sub.getLatestInvoice().equals(invoice.getId())).count();
        if (first.size() != 1 || currentInvoices != 1 || Objects.equals(first.getFirst().getId(), sub.getLatestInvoice())) throw retry();
        verifyInvoice(dispatch, subscriptionId, "subscription_create", terms.nextStart(), firstEnd, first.getFirst().getId());
        verifyInvoice(dispatch, subscriptionId, "subscription_cycle", currentStart, currentEnd, sub.getLatestInvoice());
        return new Released(new BillingCheckoutSubscriptionBindingService.Evidence(
                subscriptionId, scheduleId, terms.customer(), dispatch.paymentMethod(), terms.customer(),
                terms.price(), terms.currency(), terms.monthlyAmount(), "month", 1L, terms.taxRate(),
                terms.nextStart(), firstEnd, dispatch.livemode(), BillingApprovedCheckoutStripeGateway.metadataOf(terms)),
                new PaidWindow(currentStart, currentEnd));
    }

    private void requireCurrentWindow(Instant firstEnd, Instant start, Instant end) {
        Instant now = clock.instant();
        if (start.isBefore(firstEnd) || now.isBefore(start) || !now.isBefore(end) || !nextMonth(start).equals(end)
                || start.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).getDayOfMonth() != 1
                || !start.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalTime().equals(java.time.LocalTime.MIDNIGHT)) throw retry();
    }

    private void verifyInvoice(BillingCheckoutAttemptTransactionService.ScheduleDispatch dispatch, String subscriptionId,
                               String reason, Instant start, Instant end, String ref) throws StripeException {
        if (ref == null || ref.isBlank()) throw retry();
        var invoice = stripe.retrieveInvoice(ref);
        if (invoice == null || !ref.equals(invoice.getId()) || invoice.getLines() == null
                || invoice.getLines().getHasMore() == null || invoice.getLines().getData() == null
                || invoice.getPaymentIntent() == null || invoice.getPaymentIntent().isBlank()) throw retry();
        var lines = new ArrayList<InvoiceLineItem>();
        for (var line : invoice.getLines().autoPagingIterable()) {
            lines.add(line);
            if (lines.size() > 1) throw retry();
        }
        var intent = stripe.retrievePaymentIntent(invoice.getPaymentIntent());
        if (!matchesPaidPeriod(dispatch, subscriptionId, reason, start, end, invoice, lines, intent)) throw retry();
    }

    static boolean matchesPaidPeriod(BillingCheckoutAttemptTransactionService.ScheduleDispatch dispatch,
                                     String subscriptionId, String reason, Instant start, Instant end,
                                     Invoice invoice, List<InvoiceLineItem> lines, PaymentIntent intent) {
        var terms = dispatch.terms();
        if (invoice.getId() == null || !terms.customer().equals(invoice.getCustomer())
                || !subscriptionId.equals(invoice.getSubscription()) || !Objects.equals(dispatch.livemode(), invoice.getLivemode())
                || !reason.equals(invoice.getBillingReason()) || !"paid".equals(invoice.getStatus())
                || !Boolean.TRUE.equals(invoice.getPaid()) || Boolean.TRUE.equals(invoice.getPaidOutOfBand())
                || !"jpy".equalsIgnoreCase(invoice.getCurrency()) || !Objects.equals(terms.monthlyAmount(), invoice.getTotal())
                || !Objects.equals(terms.monthlyAmount(), invoice.getAmountPaid()) || !Objects.equals(0L, invoice.getAmountRemaining())
                || invoice.getSubscriptionDetails() == null
                || !BillingApprovedCheckoutStripeGateway.metadataOf(terms).equals(invoice.getSubscriptionDetails().getMetadata())
                || lines.size() != 1 || intent == null || invoice.getPaymentIntent() == null
                || !invoice.getPaymentIntent().equals(intent.getId()) || !invoice.getId().equals(intent.getInvoice())
                || !terms.customer().equals(intent.getCustomer()) || !dispatch.paymentMethod().equals(intent.getPaymentMethod())
                || !Objects.equals(dispatch.livemode(), intent.getLivemode()) || !"succeeded".equals(intent.getStatus())
                || !"jpy".equalsIgnoreCase(intent.getCurrency()) || !Objects.equals(terms.monthlyAmount(), intent.getAmountReceived())) {
            return false;
        }
        var line = lines.getFirst();
        if (line == null || line.getId() == null || !Boolean.FALSE.equals(line.getProration())
                || !Objects.equals(1L, line.getQuantity()) || !Objects.equals(terms.monthlyAmount(), line.getAmount())
                || !"jpy".equalsIgnoreCase(line.getCurrency()) || line.getPrice() == null
                || !terms.price().equals(line.getPrice().getId()) || line.getPeriod() == null
                || !Objects.equals(start.getEpochSecond(), line.getPeriod().getStart())
                || !Objects.equals(end.getEpochSecond(), line.getPeriod().getEnd())
                || line.getTaxAmounts() == null || line.getTaxAmounts().size() != 1
                || (invoice.getTotalDiscountAmounts() != null && invoice.getTotalDiscountAmounts().stream()
                    .anyMatch(discount -> !Objects.equals(0L, discount.getAmount())))) return false;
        var tax = line.getTaxAmounts().getFirst();
        return tax != null && terms.taxRate().equals(tax.getTaxRate()) && Boolean.TRUE.equals(tax.getInclusive())
                && tax.getAmount() != null && tax.getAmount() >= 0L && Objects.equals(invoice.getTax(), tax.getAmount());
    }

    private static Instant nextMonth(Instant start) {
        return start.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toInstant();
    }

    private StripeWebhookRetryableException retry() {
        return new StripeWebhookRetryableException("初回期間終了後の継続入金を確定できません");
    }
}
