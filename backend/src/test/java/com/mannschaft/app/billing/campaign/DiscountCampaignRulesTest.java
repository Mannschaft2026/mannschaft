package com.mannschaft.app.billing.campaign;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementScopeKind;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.mannschaft.app.billing.campaign.DiscountCampaignRules.Duration.FIRST_INVOICE;
import static com.mannschaft.app.billing.campaign.DiscountCampaignRules.Duration.MONTHS;

class DiscountCampaignRulesTest {
    private final Instant start = Instant.parse("2027-04-01T00:00:00Z");
    private final Instant end = Instant.parse("2027-05-01T00:00:00Z");

    @Test void conditionsRespectProviderRateAndDurationBoundaries() {
        assertTrue(DiscountCampaignRules.valid(start, end, 1, FIRST_INVOICE, null));
        assertTrue(DiscountCampaignRules.valid(start, end, 10000, MONTHS, 12));
        assertFalse(DiscountCampaignRules.valid(start, end, 0, FIRST_INVOICE, null));
        assertFalse(DiscountCampaignRules.valid(start, end, 10001, FIRST_INVOICE, null));
        assertFalse(DiscountCampaignRules.valid(start, end, 100, MONTHS, 0));
        assertFalse(DiscountCampaignRules.valid(start, end, 100, MONTHS, null));
        assertFalse(DiscountCampaignRules.valid(start, end, 100, FIRST_INVOICE, 1));
        assertFalse(DiscountCampaignRules.valid(start, end, 100, null, null));
        assertFalse(DiscountCampaignRules.valid(start, start, 100, FIRST_INVOICE, null));
        assertFalse(DiscountCampaignRules.valid(end, start, 100, FIRST_INVOICE, null));
        assertFalse(DiscountCampaignRules.valid(null, end, 100, FIRST_INVOICE, null));
    }

    @Test void acceptanceIsHalfOpen() {
        assertFalse(DiscountCampaignRules.accepts(start, end, start.minusNanos(1)));
        assertTrue(DiscountCampaignRules.accepts(start, end, start));
        assertTrue(DiscountCampaignRules.accepts(start, end, end.minusNanos(1)));
        assertFalse(DiscountCampaignRules.accepts(start, end, end));
        assertFalse(DiscountCampaignRules.accepts(start, end, null));
    }

    @Test void targetRequiresProductsAndScopes() {
        var product = new DiscountCampaignRules.Product(BillingProductKind.ADDON, "accounting");
        assertTrue(DiscountCampaignRules.validTargets(List.of(product), List.of(EntitlementScopeKind.ORG)));
        assertFalse(DiscountCampaignRules.validTargets(List.of(), List.of(EntitlementScopeKind.ORG)));
        assertFalse(DiscountCampaignRules.validTargets(List.of(product), List.of()));
        assertFalse(DiscountCampaignRules.validTargets(List.of(new DiscountCampaignRules.Product(null, "x")), List.of(EntitlementScopeKind.ORG)));
        assertFalse(DiscountCampaignRules.validTargets(List.of(new DiscountCampaignRules.Product(BillingProductKind.PLAN, " ")), List.of(EntitlementScopeKind.ORG)));
    }
}
