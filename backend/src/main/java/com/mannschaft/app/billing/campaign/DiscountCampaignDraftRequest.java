package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.EntitlementScopeKind;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/** 下書きに保存する対象・受付日時・割引条件。更新時には期待版番号も指定する。 */
public record DiscountCampaignDraftRequest(
        @NotBlank @Size(max = 200) String name,
        @NotEmpty List<@NotNull @Valid DiscountCampaignProduct> products,
        @NotEmpty List<@NotNull EntitlementScopeKind> scopeKinds,
        @NotNull Instant startsAt,
        @NotNull Instant endsAt,
        @NotNull Integer discountBps,
        @NotNull DiscountCampaignRules.Duration duration,
        Integer months,
        @Positive Integer usageLimit,
        @PositiveOrZero Long expectedVersion) {
}
