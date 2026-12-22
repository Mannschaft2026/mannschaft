package com.mannschaft.app.billing;

import java.time.Instant;
import java.util.UUID;

/** 初回停止を同じTX内で発行し、通知配送はAFTER_COMMITで行う。 */
public record BillingContractPriceHoldEvent(UUID contractId, EntitlementScopeKind scopeKind,
        Long scopeId, String reason, Instant checkedAt) {
}
