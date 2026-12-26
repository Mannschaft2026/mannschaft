package com.mannschaft.app.billing.api.dto;

import com.mannschaft.app.billing.BillingProductKind;

import java.time.Instant;
import java.util.UUID;

/** PR4 quote API の出力契約。 */
public record BillingQuoteResponse(
        UUID quoteId,
        BillingProductKind productKind,
        String productKey,
        Money initialTotal,
        Money nextMonthlyTotal,
        Instant expiresAt,
        Instant periodStart,
        Instant periodEnd,
        CampaignDiscount campaignDiscount) {

    public BillingQuoteResponse(UUID quoteId, BillingProductKind productKind, String productKey, Money initialTotal,
                                Money nextMonthlyTotal, Instant expiresAt, Instant periodStart, Instant periodEnd) {
        this(quoteId, productKind, productKey, initialTotal, nextMonthlyTotal, expiresAt, periodStart, periodEnd, null);
    }

    public record CampaignDiscount(long initialDiscountAmount, long nextDiscountAmount,
                                   Money initialRegularTotal, Money nextRegularTotal) { }

    public record Money(String currency, long amountIncludingTax, long amountExcludingTax,
                        long taxAmount, String taxName, Integer taxRateBasisPoints) { }
}
