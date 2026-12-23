package com.mannschaft.app.billing.api.dto;

import lombok.Builder;
import lombok.Getter;
import java.util.List;

@Getter
@Builder
public class BillingScopePriceReconcileHoldsResponse {
    private final List<BillingScopePriceReconcileResponse> items;
    private final int page;
    private final int size;
    private final long total;
}
