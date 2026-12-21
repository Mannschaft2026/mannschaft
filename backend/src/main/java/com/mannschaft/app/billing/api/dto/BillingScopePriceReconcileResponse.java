package com.mannschaft.app.billing.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;
import java.time.Instant;
import java.util.UUID;

/** 認可された所属scopeの契約だけを表示する。Stripe識別子は含まない。 */
@Getter
@Builder
@Schema(name = "BillingScopePriceReconcile")
public class BillingScopePriceReconcileResponse {
    private final UUID contractId;
    private final String productKind;
    private final String productKey;
    private final String scopeKind;
    private final Long scopeId;
    private final String reason;
    private final Instant checkedAt;
    private final String expectedUnitAmount;
    private final String currency;
    private final String observedUnitAmount;
    private final String observedCurrency;
    private final Instant observedAt;
    private final String status;
}
