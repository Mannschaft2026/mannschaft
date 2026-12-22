package com.mannschaft.app.billing.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/** 価格確認待ちの有界一覧。 */
@Getter
@Builder
@Schema(name = "BillingPriceReconcileHoldsResponse")
public class BillingPriceReconcileHoldsResponse {
    private final List<BillingPriceReconcileHoldResponse> items;
    private final int page;
    private final int size;
    private final long total;
}
