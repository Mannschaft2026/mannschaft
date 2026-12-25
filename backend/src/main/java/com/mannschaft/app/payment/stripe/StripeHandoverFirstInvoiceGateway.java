package com.mannschaft.app.payment.stripe;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceItem;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.TaxRate;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerRetrieveParams;
import com.stripe.param.InvoiceCreatePreviewParams;
import com.stripe.param.InvoiceItemListParams;
import com.stripe.param.InvoiceListParams;
import com.stripe.param.SubscriptionCreateParams;
import com.stripe.param.SubscriptionListParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 承認済みの専用 Stripe Customer に、旧契約が終了した後で初回請求を確定する。
 * 呼出元は送信開始を耐久化し、同じ引継ぎの承認、カード変更、決済送信を直列化する。
 */
@Service
public class StripeHandoverFirstInvoiceGateway {
    private static final Logger LOG = LoggerFactory.getLogger(StripeHandoverFirstInvoiceGateway.class);
    private static final Duration GRACE = Duration.ofDays(7);
    private static final Duration SAFE_IDEMPOTENCY_WINDOW = Duration.ofHours(23);
    private static final String ATTEMPT = "billingHandoverCardAttemptId";
    private static final String JPY = "jpy";
    private static final long MINIMUM_JPY_CHARGE = 50L;
    private static final Set<String> REAPPROVABLE_ERRORS =
            Set.of("card_declined", "subscription_payment_intent_requires_action");

    public record QuoteRequest(UUID registrationId, String oldSubscriptionId, String customerId,
                               String paymentMethodId, String monthlyPriceId, long firstAmountJpy,
                               long monthlyAmountJpy, Instant oldPeriodEnd, Instant nextPeriodStart) {
        public QuoteRequest {
            Objects.requireNonNull(registrationId);
            if (List.of(oldSubscriptionId, customerId, paymentMethodId, monthlyPriceId).stream().anyMatch(String::isBlank)
                    || firstAmountJpy <= 0 || monthlyAmountJpy <= 0 || !oldPeriodEnd.isBefore(nextPeriodStart)) {
                throw new IllegalArgumentException("引継ぎの請求見積条件が不正です");
            }
        }
    }

    public enum TaxBehavior {
        INCLUSIVE,
        EXCLUSIVE
    }

    public record Quote(QuoteRequest request, String productId,
                        @JsonAlias("inclusiveTaxes") Map<String, Long> taxAmounts, TaxBehavior taxBehavior) {
        public Quote {
            Objects.requireNonNull(request);
            Objects.requireNonNull(productId);
            taxBehavior = taxBehavior == null ? TaxBehavior.INCLUSIVE : taxBehavior;
            taxAmounts = Map.copyOf(taxAmounts);
            if (taxAmounts.values().stream().anyMatch(amount -> amount < 0)
                    || taxAmounts.values().stream().reduce(0L, Math::addExact) >= request.firstAmountJpy()
                    || taxBehavior == TaxBehavior.EXCLUSIVE
                            && (taxAmounts.isEmpty() || request.firstAmountJpy() != request.monthlyAmountJpy())) {
                throw new IllegalArgumentException("引継ぎの初回税額が不正です");
            }
        }

        public Quote(QuoteRequest request, String productId, Map<String, Long> taxAmounts) {
            this(request, productId, taxAmounts, TaxBehavior.INCLUSIVE);
        }

        public Map<String, Long> inclusiveTaxes() {
            return taxAmounts;
        }

    }

    public record ApprovedCharge(UUID approvalId, UUID handoverId, UUID contractId, Quote quote) {
        public ApprovedCharge {
            Objects.requireNonNull(approvalId);
            Objects.requireNonNull(handoverId);
            Objects.requireNonNull(contractId);
            Objects.requireNonNull(quote);
        }
    }

    public enum Status {
        PAID,
        WAITING_FOR_OLD_CONTRACT,
        REAPPROVAL_REQUIRED,
        RECONCILIATION_REQUIRED,
        EXPIRED
    }

    public record Settlement(String stripeSubscriptionId, String stripeInvoiceId, String paymentIntentId,
                             Instant paidAt) {
    }

    public record CollectionResult(Status status, Settlement settlement) {
        private static CollectionResult of(Status status) {
            return new CollectionResult(status, null);
        }
    }

    public Quote prepareQuote(QuoteRequest request) {
        requireChargeableAmounts(request);
        try {
            requireDedicatedCustomer(request);
            require(findSubscription(request, null).isEmpty());
            return preview(request, Subscription.retrieve(request.oldSubscriptionId()));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    public boolean oldEndedAsApproved(QuoteRequest request) {
        try {
            return oldEndedAsApproved(request, Subscription.retrieve(request.oldSubscriptionId()));
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    public CollectionResult reconcile(ApprovedCharge command, Instant firstSubmittedAt, Instant now) {
        var request = command.quote().request();
        try {
            requireDedicatedCustomer(request);
            var existing = findSubscription(request, command.approvalId());
            if (existing.isPresent()) {
                return readSettlement(command, existing.get(), firstSubmittedAt);
            }
            if (firstSubmittedAt == null && !now.isBefore(deadline(request))) {
                return CollectionResult.of(Status.EXPIRED);
            }
        } catch (StripeException | BusinessException e) {
            LOG.warn("引継ぎ初回請求のStripe再照合を保留 approvalId={}", command.approvalId());
        }
        return CollectionResult.of(Status.RECONCILIATION_REQUIRED);
    }

    public CollectionResult collect(ApprovedCharge command, Instant firstSubmittedAt, Instant now) {
        return collect(command, firstSubmittedAt, Clock.fixed(now, ZoneOffset.UTC));
    }

    public CollectionResult collect(ApprovedCharge command, Instant firstSubmittedAt, Clock clock) {
        return collect(command, firstSubmittedAt, clock, () -> null);
    }

    /**
     * 初回の送信記録は Stripe 前提をすべて取得した後で確保する。
     * 呼出元は callback 内で現在の権限・申請・承認の行を確認し、初回送信時刻を確定して返す。
     */
    public CollectionResult collect(
            ApprovedCharge command, Instant firstSubmittedAt, Clock clock, Supplier<Instant> reserveSubmission) {
        var request = command.quote().request();
        try {
            requireDedicatedCustomer(request);
            var existing = findSubscription(request, command.approvalId());
            if (existing.isPresent()) {
                return readSettlement(command, existing.get(), firstSubmittedAt);
            }
            var oldSubscription = Subscription.retrieve(request.oldSubscriptionId());
            var now = clock.instant();
            if (now.getEpochSecond() <= request.oldPeriodEnd().getEpochSecond()) {
                return CollectionResult.of(Status.WAITING_FOR_OLD_CONTRACT);
            }
            if (!now.isBefore(deadline(request))) {
                return CollectionResult.of(firstSubmittedAt == null ? Status.EXPIRED : Status.RECONCILIATION_REQUIRED);
            }
            if (firstSubmittedAt != null && !maySubmit(request, firstSubmittedAt, now)) {
                return CollectionResult.of(Status.RECONCILIATION_REQUIRED);
            }
            if (!"canceled".equals(oldSubscription.getStatus())) {
                return CollectionResult.of(Boolean.TRUE.equals(oldSubscription.getCancelAtPeriodEnd())
                        && Objects.equals(oldSubscription.getCurrentPeriodEnd(), request.oldPeriodEnd().getEpochSecond())
                        ? Status.WAITING_FOR_OLD_CONTRACT : Status.RECONCILIATION_REQUIRED);
            }
            require(oldEndedAsApproved(request, oldSubscription));
            requireChargeableAmounts(request);
            if (!command.quote().equals(preview(request, oldSubscription))) {
                // 再送の前に条件が変わっても、先行した送信の結果が不明な間は別の承認を通さない。
                return CollectionResult.of(firstSubmittedAt == null ? Status.REAPPROVAL_REQUIRED
                        : Status.RECONCILIATION_REQUIRED);
            }
            var params = subscriptionParams(command);
            var options = RequestOptions.builder()
                    .setIdempotencyKey("billing-handover-card-subscription-" + command.approvalId())
                    .setMaxNetworkRetries(0).build();
            var beforeReservation = clock.instant();
            if (!beforeReservation.isBefore(deadline(request))) {
                return CollectionResult.of(firstSubmittedAt == null ? Status.EXPIRED : Status.RECONCILIATION_REQUIRED);
            }
            Instant submittedAt = firstSubmittedAt == null ? reserveSubmission.get() : firstSubmittedAt;
            var beforePost = clock.instant();
            if (!maySubmit(request, submittedAt, beforePost)) {
                return CollectionResult.of(submittedAt == null && !beforePost.isBefore(deadline(request))
                        ? Status.EXPIRED : Status.RECONCILIATION_REQUIRED);
            }
            Subscription subscription;
            try {
                subscription = Subscription.create(params, options);
            } catch (StripeException e) {
                return recover(command, submittedAt, e);
            }
            return readSettlement(command, subscription.getId(), submittedAt);
        } catch (StripeException | BusinessException e) {
            LOG.warn("引継ぎ初回請求のStripe照合を保留 approvalId={}", command.approvalId());
            return CollectionResult.of(Status.RECONCILIATION_REQUIRED);
        }
    }

    private static Instant deadline(QuoteRequest request) {
        var grace = request.oldPeriodEnd().plus(GRACE);
        return grace.isBefore(request.nextPeriodStart()) ? grace : request.nextPeriodStart();
    }

    private static boolean validSubmission(QuoteRequest request, Instant firstSubmittedAt) {
        return firstSubmittedAt != null && !firstSubmittedAt.isBefore(request.oldPeriodEnd())
                && firstSubmittedAt.isBefore(deadline(request));
    }

    private static boolean maySubmit(QuoteRequest request, Instant firstSubmittedAt, Instant now) {
        return validSubmission(request, firstSubmittedAt) && !firstSubmittedAt.isAfter(now)
                && now.getEpochSecond() > request.oldPeriodEnd().getEpochSecond()
                && now.isBefore(deadline(request)) && now.isBefore(firstSubmittedAt.plus(SAFE_IDEMPOTENCY_WINDOW));
    }

    private CollectionResult recover(ApprovedCharge command, Instant firstSubmittedAt, StripeException failure) {
        LOG.warn("引継ぎ初回請求のStripe応答を照合 approvalId={} requestId={} status={}",
                command.approvalId(), failure.getRequestId(), failure.getStatusCode());
        try {
            var request = command.quote().request();
            requireDedicatedCustomer(request);
            var existing = findSubscription(request, command.approvalId());
            if (existing.isPresent()) {
                return readSettlement(command, existing.get(), firstSubmittedAt);
            }
            if (Objects.equals(failure.getStatusCode(), 402) && failure.getCode() != null
                    && REAPPROVABLE_ERRORS.contains(failure.getCode()) && !hasInvoice(request.customerId())) {
                return CollectionResult.of(Status.REAPPROVAL_REQUIRED);
            }
        } catch (StripeException | BusinessException e) {
            LOG.warn("引継ぎ初回請求のStripe再照合を保留 approvalId={}", command.approvalId());
        }
        return CollectionResult.of(Status.RECONCILIATION_REQUIRED);
    }

    private static Optional<String> findSubscription(QuoteRequest request, UUID approvalId) throws StripeException {
        var params = SubscriptionListParams.builder().setCustomer(request.customerId())
                .setStatus(SubscriptionListParams.Status.ALL).setLimit(100L).build();
        String subscriptionId = null;
        for (var subscription : Subscription.list(params).autoPagingIterable()) {
            var metadata = subscription.getMetadata();
            require(subscriptionId == null && approvalId != null && metadata != null
                    && approvalId.toString().equals(metadata.get(ATTEMPT))
                    && request.customerId().equals(subscription.getCustomer()) && subscription.getId() != null);
            subscriptionId = subscription.getId();
        }
        return Optional.ofNullable(subscriptionId);
    }

    private static boolean oldEndedAsApproved(QuoteRequest request, Subscription oldSubscription) {
        long oldPeriodEnd = request.oldPeriodEnd().getEpochSecond();
        return request.oldSubscriptionId().equals(oldSubscription.getId())
                && "canceled".equals(oldSubscription.getStatus())
                && Objects.equals(oldSubscription.getEndedAt(), oldPeriodEnd)
                && Objects.equals(oldSubscription.getCurrentPeriodEnd(), oldPeriodEnd);
    }

    private static Customer requireDedicatedCustomer(QuoteRequest request) throws StripeException {
        var customer = Customer.retrieve(request.customerId(),
                CustomerRetrieveParams.builder().addExpand("cash_balance").build(), null);
        require(request.customerId().equals(customer.getId()) && !Boolean.TRUE.equals(customer.getDeleted())
                && customer.getMetadata() != null
                && request.registrationId().toString().equals(customer.getMetadata().get(ATTEMPT)));
        return customer;
    }

    private static List<String> requireOldPlan(
            QuoteRequest request, Subscription old, Price activePrice, TaxBehavior taxBehavior) {
        var items = old.getItems();
        require(request.oldSubscriptionId().equals(old.getId())
                && Objects.equals(old.getCurrentPeriodEnd(), request.oldPeriodEnd().getEpochSecond())
                && items != null && Boolean.FALSE.equals(items.getHasMore())
                && items.getData() != null && items.getData().size() == 1
                && (old.getAutomaticTax() == null || Boolean.FALSE.equals(old.getAutomaticTax().getEnabled()))
                && old.getDiscount() == null && empty(old.getDiscounts()));
        var originalItem = items.getData().getFirst();
        var originalPrice = originalItem.getPrice();
        require(Objects.equals(originalItem.getQuantity(), 1L)
                && empty(originalItem.getDiscounts())
                && request.monthlyPriceId().equals(activePrice.getId()) && Boolean.TRUE.equals(activePrice.getActive())
                && isMonthlyPrice(activePrice, taxBehavior) && isMonthlyPrice(originalPrice, taxBehavior)
                && activePrice.getUnitAmount().equals(originalPrice.getUnitAmount())
                && activePrice.getProduct() != null && activePrice.getProduct().equals(originalPrice.getProduct())
                && (taxBehavior == TaxBehavior.EXCLUSIVE
                        || Objects.equals(activePrice.getUnitAmount(), request.monthlyAmountJpy())));
        var rates = !empty(originalItem.getTaxRates()) ? originalItem.getTaxRates() : old.getDefaultTaxRates();
        if (empty(rates)) {
            require(taxBehavior == TaxBehavior.INCLUSIVE);
            return List.of();
        }
        boolean inclusive = taxBehavior == TaxBehavior.INCLUSIVE;
        require(rates.stream().allMatch(rate -> rate.getId() != null && Objects.equals(rate.getInclusive(), inclusive)
                && Boolean.TRUE.equals(rate.getActive())));
        return rates.stream().map(TaxRate::getId).distinct().sorted().toList();
    }

    private static boolean isMonthlyPrice(Price price, TaxBehavior taxBehavior) {
        return price != null && JPY.equals(price.getCurrency())
                && taxBehavior.name().equalsIgnoreCase(price.getTaxBehavior())
                && price.getUnitAmount() != null && price.getUnitAmount() > 0 && price.getRecurring() != null
                && "month".equals(price.getRecurring().getInterval())
                && Objects.equals(price.getRecurring().getIntervalCount(), 1L)
                && "licensed".equals(price.getRecurring().getUsageType());
    }

    private static void requireCleanCustomer(QuoteRequest request) throws StripeException {
        var customer = requireDedicatedCustomer(request);
        var balanceByCurrency = customer.getInvoiceCreditBalance();
        var cashBalance = customer.getCashBalance();
        var invoiceSettings = customer.getInvoiceSettings();
        require(Objects.equals(customer.getBalance(), 0L)
                && zeroBalance(balanceByCurrency) && (cashBalance == null || zeroBalance(cashBalance.getAvailable()))
                && customer.getDiscount() == null && customer.getDefaultSource() == null
                && "none".equals(customer.getTaxExempt())
                && (invoiceSettings == null || invoiceSettings.getDefaultPaymentMethod() == null
                        || request.paymentMethodId().equals(invoiceSettings.getDefaultPaymentMethod())));
        var method = PaymentMethod.retrieve(request.paymentMethodId());
        require(request.paymentMethodId().equals(method.getId()) && request.customerId().equals(method.getCustomer())
                && "card".equals(method.getType()) && method.getCard() != null);
        var pending = InvoiceItem.list(InvoiceItemListParams.builder().setCustomer(request.customerId())
                .setPending(true).setLimit(1L).build());
        require(pending.getData().isEmpty() && Boolean.FALSE.equals(pending.getHasMore()) && !hasInvoice(request.customerId()));
    }

    private static boolean zeroBalance(Map<String, Long> amounts) {
        return amounts == null || amounts.values().stream().allMatch(amount -> Objects.equals(amount, 0L));
    }

    private static boolean hasInvoice(String customerId) throws StripeException {
        var invoices = Invoice.list(InvoiceListParams.builder().setCustomer(customerId).setLimit(1L).build());
        return !invoices.getData().isEmpty() || !Boolean.FALSE.equals(invoices.getHasMore());
    }

    private static Quote preview(QuoteRequest request, Subscription old) throws StripeException {
        requireCleanCustomer(request);
        var monthlyPrice = Price.retrieve(request.monthlyPriceId());
        require("inclusive".equals(monthlyPrice.getTaxBehavior()) || "exclusive".equals(monthlyPrice.getTaxBehavior()));
        boolean inclusive = "inclusive".equals(monthlyPrice.getTaxBehavior());
        var taxBehavior = inclusive ? TaxBehavior.INCLUSIVE : TaxBehavior.EXCLUSIVE;
        var taxRates = requireOldPlan(request, old, monthlyPrice, taxBehavior);
        var details = InvoiceCreatePreviewParams.SubscriptionDetails.builder()
                .addItem(InvoiceCreatePreviewParams.SubscriptionDetails.Item.builder()
                        .setPrice(request.monthlyPriceId()).setQuantity(1L).build())
                .addAllDefaultTaxRate(taxRates).setStartDate(request.oldPeriodEnd().getEpochSecond())
                .setBillingCycleAnchor(request.nextPeriodStart().getEpochSecond())
                .setProrationBehavior(InvoiceCreatePreviewParams.SubscriptionDetails.ProrationBehavior.CREATE_PRORATIONS)
                .build();
        var invoice = Invoice.createPreview(InvoiceCreatePreviewParams.builder().setCustomer(request.customerId())
                .setSubscriptionDetails(details).build());
        require(JPY.equals(invoice.getCurrency()) && Objects.equals(invoice.getTotal(), request.firstAmountJpy())
                && Objects.equals(invoice.getAmountDue(), request.firstAmountJpy())
                && Objects.equals(invoice.getStartingBalance(), 0L)
                && invoice.getTotalTaxAmounts() != null);
        var lines = invoice.getLines();
        require(lines != null && Boolean.FALSE.equals(lines.getHasMore())
                && lines.getData() != null && lines.getData().size() == 1);
        var line = lines.getData().getFirst();
        require(JPY.equals(line.getCurrency()) && Objects.equals(line.getAmount(), monthlyPrice.getUnitAmount())
                && Objects.equals(line.getQuantity(), 1L) && line.getPrice() != null
                && request.monthlyPriceId().equals(line.getPrice().getId()) && line.getPeriod() != null
                && Objects.equals(line.getPeriod().getStart(), request.oldPeriodEnd().getEpochSecond())
                && Objects.equals(line.getPeriod().getEnd(), request.nextPeriodStart().getEpochSecond()));
        var taxes = new TreeMap<String, Long>();
        taxRates.forEach(rate -> taxes.put(rate, 0L));
        for (var tax : invoice.getTotalTaxAmounts()) {
            require(taxes.containsKey(tax.getTaxRate()) && tax.getAmount() != null && tax.getAmount() >= 0
                    && Objects.equals(tax.getInclusive(), inclusive));
            taxes.merge(tax.getTaxRate(), tax.getAmount(), Math::addExact);
        }
        long totalTax = taxes.values().stream().mapToLong(Long::longValue).sum();
        require(totalTax <= request.firstAmountJpy()
                && Objects.equals(invoice.getTotalExcludingTax(), request.firstAmountJpy() - totalTax));
        return new Quote(request, monthlyPrice.getProduct(), taxes, taxBehavior);
    }

    private static void requireChargeableAmounts(QuoteRequest request) {
        // 旧期末から1か月分の税を含む額を、Stripe が確実にカードで回収できる場合だけ扱う。
        if (request.firstAmountJpy() != request.monthlyAmountJpy() || request.firstAmountJpy() < MINIMUM_JPY_CHARGE) {
            throw new BusinessException(PaymentErrorCode.STRIPE_PRICE_MISMATCH);
        }
    }

    static SubscriptionCreateParams subscriptionParams(ApprovedCharge command) {
        var quote = command.quote();
        var request = quote.request();
        var taxRates = quote.taxAmounts().keySet().stream().sorted().toList();
        return SubscriptionCreateParams.builder().setCustomer(request.customerId())
                .setDefaultPaymentMethod(request.paymentMethodId()).setOffSession(true)
                .setPaymentBehavior(SubscriptionCreateParams.PaymentBehavior.ERROR_IF_INCOMPLETE)
                .setCollectionMethod(SubscriptionCreateParams.CollectionMethod.CHARGE_AUTOMATICALLY)
                .setBackdateStartDate(request.oldPeriodEnd().getEpochSecond())
                .setBillingCycleAnchor(request.nextPeriodStart().getEpochSecond())
                .setProrationBehavior(SubscriptionCreateParams.ProrationBehavior.CREATE_PRORATIONS)
                .addItem(SubscriptionCreateParams.Item.builder().setPrice(request.monthlyPriceId()).setQuantity(1L).build())
                .addAllDefaultTaxRate(taxRates)
                .putMetadata(ATTEMPT, command.approvalId().toString())
                .putMetadata(StripeHandoverFirstInvoiceEvidence.FIRST_INVOICE_MODE,
                        StripeHandoverFirstInvoiceEvidence.BACKDATED_MONTH)
                .putMetadata("handoverRequestId", command.handoverId().toString())
                .putMetadata("billingContractId", command.contractId().toString()).build();
    }

    private static CollectionResult readSettlement(
            ApprovedCharge command, String subscriptionId, Instant firstSubmittedAt) {
        var quote = command.quote();
        var r = quote.request();
        if (!validSubmission(r, firstSubmittedAt)) {
            return CollectionResult.of(Status.RECONCILIATION_REQUIRED);
        }
        var terms = new StripeHandoverFirstInvoiceEvidence.Terms(subscriptionId, r.oldSubscriptionId(),
                r.customerId(), r.paymentMethodId(), command.approvalId().toString(), command.handoverId().toString(),
                command.contractId().toString(), quote.productId(), r.monthlyPriceId(), r.firstAmountJpy(),
                r.monthlyAmountJpy(), r.oldPeriodEnd().getEpochSecond(), r.nextPeriodStart().getEpochSecond(),
                quote.taxAmounts(), quote.taxBehavior() == TaxBehavior.INCLUSIVE);
        return StripeHandoverFirstInvoiceEvidence.read(terms)
                .filter(evidence -> evidence.paidAt() >= firstSubmittedAt.getEpochSecond())
                .map(evidence -> new CollectionResult(Status.PAID, new Settlement(subscriptionId, evidence.invoiceId(),
                        evidence.paymentIntentId(), Instant.ofEpochSecond(evidence.paidAt()))))
                .orElseGet(() -> CollectionResult.of(Status.RECONCILIATION_REQUIRED));
    }

    private static boolean empty(List<?> entries) {
        return entries == null || entries.isEmpty();
    }

    private static void require(boolean assertion) {
        if (!assertion) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
    }
}
