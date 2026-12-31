package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.BillingProductKind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 割引対象の課金カタログの商品。 */
public record DiscountCampaignProduct(
        @NotNull BillingProductKind productKind,
        @NotBlank @Size(max = 100) String productKey) {
}
