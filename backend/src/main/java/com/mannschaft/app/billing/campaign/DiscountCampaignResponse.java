package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.EntitlementScopeKind;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 運営が照会できるキャンペーンの現在の条件。 */
public record DiscountCampaignResponse(
        UUID id,
        String status,
        long version,
        int revision,
        String name,
        List<DiscountCampaignProduct> products,
        List<EntitlementScopeKind> scopeKinds,
        Instant startsAt,
        Instant endsAt,
        int discountBps,
        DiscountCampaignRules.Duration duration,
        Integer months,
        Integer usageLimit) {
}
