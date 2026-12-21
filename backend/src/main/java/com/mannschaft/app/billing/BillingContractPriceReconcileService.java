package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * 現在価格の観測をDBトランザクションの外で行う。
 * 書込TXからの要求はAFTER_COMMITで接続し、未コミットの行ロックを保持したまま同期呼出ししない。
 * NOT_SUPPORTEDはcommit後にも残る呼出元のTXコンテキストを中断する。
 */
@Service
@RequiredArgsConstructor
public class BillingContractPriceReconcileService {
    private final BillingContractPriceReconcileStateWriter stateWriter;
    private final BillingPriceObservationGateway gateway;

    public enum Outcome { MATCHED, MISMATCHED, INDETERMINATE }

    public record ReconcileResult(UUID contractId, long version, String reason, Instant checkedAt,
            Outcome outcome, BigDecimal observedUnitAmount, String observedCurrency) { }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReconcileResult reconcile(UUID contractId, long expectedVersion) {
        return reconcilePlan(stateWriter.begin(contractId, expectedVersion));
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReconcileResult reconcile(UUID contractId) {
        return reconcilePlan(stateWriter.begin(contractId, null));
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReconcileResult reconcile(UUID contractId, long expectedVersion,
            EntitlementScopeKind expectedScopeKind, Long expectedScopeId) {
        return reconcilePlan(stateWriter.begin(contractId, expectedVersion, expectedScopeKind, expectedScopeId));
    }

    private ReconcileResult reconcilePlan(BillingContractPriceReconcileStateWriter.Plan plan) {
        BillingPriceObservationGateway.Observation observation = null;
        if (plan.observable()) {
            try {
                observation = gateway.observe(plan.subscriptionRef());
            } catch (RuntimeException ignored) {
                // 取得失敗は一致の証拠にならない。停止を維持して再検査可能にする。
            }
        }
        return stateWriter.complete(plan, observation);
    }
}
