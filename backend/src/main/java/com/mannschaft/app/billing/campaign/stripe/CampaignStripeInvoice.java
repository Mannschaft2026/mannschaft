package com.mannschaft.app.billing.campaign.stripe;

import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.stripe.exception.StripeException;
import com.stripe.model.Coupon;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.TaxRate;
import com.stripe.net.RequestOptions;
import com.stripe.param.CouponCreateParams;
import com.stripe.param.InvoiceAddLinesParams.Line.PriceData.TaxBehavior;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceFinalizeInvoiceParams;
import com.stripe.param.InvoiceUpdateParams;
import com.stripe.param.common.EmptyParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 割引用の単発請求を操作し、照合に必要なStripeの事実だけを返す。 */
@Component
public class CampaignStripeInvoice {
    public record Terms(String product, String price, String taxRate, String coupon, boolean inclusive) { }
    public record Amounts(long base, long discount, long tax, long net, long total, String currency) { }
    public record Facts(String id, String customer, String state, String operation, String product, String price,
                        String taxRate, boolean inclusive, Amounts amounts, long due, long paid,
                        long startingBalance, Long endingBalance, Instant paidAt, String paymentMethod,
                        String paymentStatus, String hostedUrl, boolean liveMode, Instant periodEnd,
                        String subscription, String billingReason, long amountReceived, boolean paidOutOfBand) { }

    public Terms resolve(String priceId, long monthlyAmount, String taxRateId, boolean inclusive, int taxBps,
                         int discountBps, String revisionKey) {
        try {
            Price price = Price.retrieve(priceId);
            TaxRate rate = TaxRate.retrieve(taxRateId);
            if (!Boolean.TRUE.equals(price.getActive()) || !"jpy".equals(price.getCurrency())
                    || price.getProduct() == null || !Objects.equals(monthlyAmount, price.getUnitAmount())
                    || price.getRecurring() == null || !"month".equals(price.getRecurring().getInterval())
                    || !Objects.equals(1L, price.getRecurring().getIntervalCount())
                    || !"licensed".equals(price.getRecurring().getUsageType())
                    || !(inclusive ? "inclusive" : "exclusive").equals(price.getTaxBehavior())
                    || !Boolean.TRUE.equals(rate.getActive()) || !Objects.equals(rate.getInclusive(), inclusive)
                    || rate.getPercentage() == null
                    || rate.getPercentage().compareTo(BigDecimal.valueOf(taxBps, 2)) != 0
                    || !Objects.equals(price.getLivemode(), rate.getLivemode())) {
                throw unavailable();
            }
            Coupon coupon = Coupon.create(CouponCreateParams.builder()
                    .setPercentOff(BigDecimal.valueOf(discountBps, 2))
                    .setDuration(CouponCreateParams.Duration.FOREVER)
                    .setAppliesTo(CouponCreateParams.AppliesTo.builder().addProduct(price.getProduct()).build())
                    .build(), options(revisionKey, "coupon"));
            return new Terms(price.getProduct(), priceId, taxRateId, coupon.getId(), inclusive);
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public Facts draft(String customer, Terms terms, long amount, String operation) {
        try {
            var params = InvoiceCreateParams.builder().setCustomer(customer)
                    .setCurrency("jpy").setAutoAdvance(false)
                    .setCollectionMethod(InvoiceCreateParams.CollectionMethod.SEND_INVOICE)
                    .setDaysUntilDue(1L)
                    .setPendingInvoiceItemsBehavior(InvoiceCreateParams.PendingInvoiceItemsBehavior.EXCLUDE)
                    .putMetadata("campaignOperation", operation);
            if (terms.coupon() != null) {
                params.addDiscount(InvoiceCreateParams.Discount.builder().setCoupon(terms.coupon()).build());
            } else {
                params.setDiscounts(EmptyParam.EMPTY);
            }
            Invoice invoice = Invoice.create(params.build(), options(operation, "draft"));
            try {
                return read(invoice.addLines(InitialInvoiceParams.line(terms.product(), "jpy", amount,
                        terms.inclusive() ? TaxBehavior.INCLUSIVE : TaxBehavior.EXCLUSIVE, terms.taxRate()),
                        options(operation, "line")));
            } catch (RuntimeException | StripeException failure) {
                try {
                    deleteDraft(invoice.getId(), operation);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public Facts retrieve(String invoiceId) {
        try {
            return read(Invoice.retrieve(invoiceId));
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public boolean deleteDraft(String invoiceId, String operation) {
        try {
            Invoice invoice = Invoice.retrieve(invoiceId);
            if ("draft".equals(invoice.getStatus())
                    && operation.equals(invoice.getMetadata().get("campaignOperation"))) {
                return Boolean.TRUE.equals(invoice.delete(options(operation, "delete")).getDeleted());
            }
            return false;
        } catch (com.stripe.exception.InvalidRequestException ex) {
            if (!"resource_missing".equals(ex.getCode())) throw unavailable();
            return true;
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public String scheduleOf(String subscription, String customer, boolean live) {
        try {
            var value = Subscription.retrieve(subscription);
            if (!customer.equals(value.getCustomer()) || !Objects.equals(live, value.getLivemode())) throw unavailable();
            return value.getSchedule();
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public Facts finalizeInvoice(String invoiceId, String paymentMethod, String operation) {
        try {
            Invoice invoice = Invoice.retrieve(invoiceId);
            if (!"draft".equals(invoice.getStatus())) {
                return read(invoice);
            }
            invoice = invoice.update(InvoiceUpdateParams.builder().setDefaultPaymentMethod(paymentMethod)
                    .setAutoAdvance(false).build(), options(operation, "method"));
            return read(invoice.finalizeInvoice(InvoiceFinalizeInvoiceParams.builder().setAutoAdvance(false).build(),
                    options(operation, "finalize")));
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    public Facts voidInvoice(String invoiceId, String operation) {
        try {
            Invoice invoice = Invoice.retrieve(invoiceId);
            return "open".equals(invoice.getStatus())
                    ? read(invoice.voidInvoice(options(operation, "void"))) : read(invoice);
        } catch (StripeException ex) {
            throw unavailable();
        }
    }

    private Facts read(Invoice invoice) throws StripeException {
        var lines = invoice.getLines();
        if (lines == null || !Boolean.FALSE.equals(lines.getHasMore()) || lines.getData() == null
                || lines.getData().size() != 1 || invoice.getLivemode() == null || invoice.getMetadata() == null) {
            throw unavailable();
        }
        InvoiceLineItem line = lines.getData().getFirst();
        List<TaxRate> rates = line.getTaxRates();
        if (rates == null || rates.isEmpty()) rates = invoice.getDefaultTaxRates();
        if (!Long.valueOf(1L).equals(line.getQuantity()) || line.getPrice() == null || rates == null
                || rates.size() != 1 || !Objects.equals(line.getCurrency(), invoice.getCurrency())) {
            throw unavailable();
        }
        long discount = total(invoice.getTotalDiscountAmounts(), Invoice.TotalDiscountAmount::getAmount);
        long tax = total(invoice.getTotalTaxAmounts(), Invoice.TotalTaxAmount::getAmount);
        if (discount != total(line.getDiscountAmounts(), InvoiceLineItem.DiscountAmount::getAmount)
                || tax != total(line.getTaxAmounts(), InvoiceLineItem.TaxAmount::getAmount)) {
            throw unavailable();
        }
        var money = new Amounts(number(line.getAmount()), discount, tax, number(invoice.getTotalExcludingTax()),
                number(invoice.getTotal()), invoice.getCurrency());
        Long paidAt = invoice.getStatusTransitions() == null ? null : invoice.getStatusTransitions().getPaidAt();
        PaymentIntent payment = invoice.getPaymentIntent() == null ? null : PaymentIntent.retrieve(invoice.getPaymentIntent());
        if (payment != null && (!Objects.equals(invoice.getCustomer(), payment.getCustomer())
                || !Objects.equals(invoice.getLivemode(), payment.getLivemode()))) {
            throw unavailable();
        }
        return new Facts(invoice.getId(), invoice.getCustomer(), invoice.getStatus(),
                invoice.getMetadata().get("campaignOperation"), line.getPrice().getProduct(), line.getPrice().getId(), rates.getFirst().getId(),
                Boolean.TRUE.equals(rates.getFirst().getInclusive()), money, number(invoice.getAmountDue()),
                number(invoice.getAmountPaid()), number(invoice.getStartingBalance()), invoice.getEndingBalance(),
                paidAt == null ? null : Instant.ofEpochSecond(paidAt), payment == null ? null : payment.getPaymentMethod(),
                payment == null ? null : payment.getStatus(), invoice.getHostedInvoiceUrl(), invoice.getLivemode(),
                line.getPeriod() == null || line.getPeriod().getEnd() == null ? null : Instant.ofEpochSecond(line.getPeriod().getEnd()),
                invoice.getSubscription(), invoice.getBillingReason(),
                payment == null ? 0 : number(payment.getAmountReceived()), Boolean.TRUE.equals(invoice.getPaidOutOfBand()));
    }

    private <T> long total(List<T> items, java.util.function.Function<T, Long> amount) {
        return items == null ? 0L : items.stream().mapToLong(item -> number(amount.apply(item))).sum();
    }

    private long number(Long value) {
        if (value == null) {
            throw unavailable();
        }
        return value;
    }

    private RequestOptions options(String operation, String step) {
        return RequestOptions.builder().setIdempotencyKey("campaign:" + operation + ":" + step).build();
    }

    private BusinessException unavailable() {
        return new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE);
    }
}
