package com.mannschaft.app.billing;

import java.util.UUID;

/** 所有確認済みの更新を、Webhook のコミット後に外部照合するための依頼。 */
public record BillingContractPriceReconcileRequestedEvent(UUID contractId) {
}
