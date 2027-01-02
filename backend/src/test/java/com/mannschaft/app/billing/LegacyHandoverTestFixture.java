package com.mannschaft.app.billing;

import java.util.UUID;

/** 旧Checkoutで承諾済みとなった保存データを、復旧試験用に外部決済なしで用意する。 */
public final class LegacyHandoverTestFixture {
    private LegacyHandoverTestFixture() { }

    public static UUID recordAccepted(BillingPayerHandoverActorOperations operations, EntitlementScopeKind scopeKind,
            long scopeId, UUID handoverId, long actorId) {
        return operations.transitionToAccepted(scopeKind, scopeId, handoverId, actorId).newContractId();
    }
}
