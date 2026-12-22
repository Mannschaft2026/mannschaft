package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.*;
import com.mannschaft.app.billing.BillingContractPriceReconcileService.Outcome;
import com.mannschaft.app.billing.BillingContractPriceReconcileStateWriter.Plan;
import com.mannschaft.app.billing.BillingContractPriceReconcileStateWriter.Snapshot;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileHoldsResponse;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 所属先の課金管理者だけが停止一覧、読み取り観測、明示再照合を行える。 */
@Service
@RequiredArgsConstructor
public class BillingScopePriceReconcileService {
    private final BillingAccessGuard access;
    private final BillingScopedPriceHoldQueryRepository holds;
    private final BillingContractRepository contracts;
    private final BillingPriceBandVersionRepository bands;
    private final BillingContractPriceReconcileStateWriter stateWriter;
    private final BillingPriceObservationGateway gateway;
    private final BillingContractPriceReconcileService reconcile;
    @Qualifier("wallClock")
    private final Clock clock;

    @Transactional(readOnly = true)
    public BillingScopePriceReconcileHoldsResponse list(long actorId, EntitlementScopeKind kind, Long scopeId,
                                                       int page, int size) {
        authorize(actorId, kind, scopeId);
        var pageable = PageRequests.of(page, size, 100);
        var found = holds.findForScope(kind, scopeId, pageable);
        if (found.getContent().stream().anyMatch(c -> c.getScopeKind() != kind || !Objects.equals(c.getScopeId(), scopeId))) {
            throw new IllegalStateException("scope外の契約を一覧に含められません");
        }
        var ids = found.getContent().stream().map(BillingContractEntity::getPriceBandVersionId)
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, BillingPriceBandVersionEntity> priceBands = ids.isEmpty() ? Map.of() : bands.findAllById(ids).stream()
                .collect(Collectors.toMap(BillingPriceBandVersionEntity::getId, Function.identity()));
        var items = found.getContent().stream().map(c -> fromContract(c, priceBands.get(c.getPriceBandVersionId()))).toList();
        return BillingScopePriceReconcileHoldsResponse.builder().items(items).page(pageable.getPageNumber())
                .size(pageable.getPageSize()).total(found.getTotalElements()).build();
    }

    /** 観測中はDBトランザクションを保持しない。前後のfull snapshot一致時だけ観測を返す。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public BillingScopePriceReconcileResponse detail(long actorId, EntitlementScopeKind kind, Long scopeId, UUID id) {
        authorize(actorId, kind, scopeId);
        BillingContractEntity contract = requireHeldContract(kind, scopeId, id);
        Plan before = stateWriter.begin(id, contract.getVersion(), kind, scopeId);
        requireHeld(before.snapshot());
        BillingPriceObservationGateway.Observation observation = null;
        Instant observedAt = null;
        if (before.observable()) {
            try {
                observation = gateway.observe(before.subscriptionRef());
                observedAt = clock.instant();
            } catch (RuntimeException ignored) {
                // 読取失敗は未確認。保存済み停止は変更しない。
            }
        }
        Plan after = stateWriter.begin(id, null, kind, scopeId);
        requireHeld(after.snapshot());
        authorize(actorId, kind, scopeId);
        boolean valid = before.snapshot().equals(after.snapshot()) && trustworthy(before, observation);
        var item = valid ? observation.items().getFirst() : null;
        return fromSnapshot(after.snapshot(), item == null ? null : item.unitAmountDecimal().stripTrailingZeros().toPlainString(),
                item == null ? null : item.currency(), valid ? observedAt : null, valid ? "HELD" : "UNVERIFIED");
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public BillingScopePriceReconcileResponse reconcile(long actorId, EntitlementScopeKind kind, Long scopeId, UUID id) {
        authorize(actorId, kind, scopeId);
        BillingContractEntity contract = requireHeldContract(kind, scopeId, id);
        Snapshot before = stateWriter.begin(id, contract.getVersion(), kind, scopeId).snapshot();
        requireHeld(before);
        var result = reconcile.reconcile(id, contract.getVersion(), kind, scopeId);
        Snapshot current = stateWriter.begin(id, null, kind, scopeId).snapshot();
        authorize(actorId, kind, scopeId);
        boolean same = Objects.equals(current.version(), result.version())
                && Objects.equals(current.checkedAt(), result.checkedAt()) && sameContext(before, current)
                && (result.outcome() == Outcome.INDETERMINATE || current.requestedAt() == null);
        boolean observed = same && result.outcome() != Outcome.INDETERMINATE && result.observedUnitAmount() != null
                && result.observedCurrency() != null;
        String status = "UNVERIFIED";
        if (same && result.outcome() != Outcome.INDETERMINATE) {
            if (current.reason() != null) status = "HELD";
            else if (result.outcome() == Outcome.MATCHED) status = "RECOVERED";
        }
        return fromSnapshot(current, observed ? result.observedUnitAmount().stripTrailingZeros().toPlainString() : null,
                observed ? result.observedCurrency() : null, observed ? result.checkedAt() : null, status);
    }

    private void authorize(long actorId, EntitlementScopeKind kind, Long scopeId) {
        if ((kind != EntitlementScopeKind.TEAM && kind != EntitlementScopeKind.ORG) || scopeId == null || scopeId <= 0) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        if (access.canManageByActorId(actorId, kind, scopeId)) return;
        throw new BusinessException(access.isScopeMember(actorId, kind, scopeId)
                ? EntitlementErrorCode.SCOPE_FORBIDDEN : EntitlementErrorCode.CONTRACT_NOT_FOUND);
    }

    private BillingContractEntity requireHeldContract(EntitlementScopeKind kind, Long scopeId, UUID id) {
        BillingContractEntity c = contracts.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (c.getScopeKind() != kind || !Objects.equals(c.getScopeId(), scopeId) || c.getPriceReconcileReason() == null
                || (c.getStatus() != ContractStatus.ACTIVE && c.getStatus() != ContractStatus.PAST_DUE)) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        return c;
    }

    private void requireHeld(Snapshot snapshot) {
        if (snapshot.reason() == null || (snapshot.status() != ContractStatus.ACTIVE && snapshot.status() != ContractStatus.PAST_DUE)) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
    }

    private boolean trustworthy(Plan plan, BillingPriceObservationGateway.Observation observation) {
        return plan.observable() && observation != null && observation.itemsComplete()
                && observation.pendingChange() == BillingPriceObservationGateway.PendingChange.NO
                && Objects.equals(plan.subscriptionRef(), observation.subscriptionRef())
                && Objects.equals(plan.snapshot().observedCustomerRef(), observation.customerRef())
                && observation.items().size() == 1 && observation.items().getFirst().priceRef() != null
                && !observation.items().getFirst().priceRef().isBlank()
                && observation.items().getFirst().unitAmountDecimal() != null
                && observation.items().getFirst().currency() != null
                && !observation.items().getFirst().currency().isBlank();
    }

    /** 状態・照合時刻以外の観測根拠が結果返却まで変化していないこと。 */
    private boolean sameContext(Snapshot a, Snapshot b) {
        return Objects.equals(a.contractId(), b.contractId()) && a.scopeKind() == b.scopeKind()
                && Objects.equals(a.scopeId(), b.scopeId()) && Objects.equals(a.bandId(), b.bandId())
                && Objects.equals(a.customerId(), b.customerId()) && Objects.equals(a.subscriptionRef(), b.subscriptionRef())
                && Objects.equals(a.customerRef(), b.customerRef())
                && Objects.equals(a.initialCardRegistrationId(), b.initialCardRegistrationId()) && a.kind() == b.kind()
                && Objects.equals(a.productKey(), b.productKey()) && a.status() == b.status()
                && Objects.equals(a.priceJpySnapshot(), b.priceJpySnapshot())
                && Objects.equals(a.memberCountSnapshot(), b.memberCountSnapshot())
                && Objects.equals(a.bandNoSnapshot(), b.bandNoSnapshot())
                && Objects.equals(a.band(), b.band()) && Objects.equals(a.customer(), b.customer())
                && Objects.equals(a.latestOperation(), b.latestOperation()) && Objects.equals(a.operationId(), b.operationId())
                && a.pendingChange() == b.pendingChange();
    }

    private BillingScopePriceReconcileResponse fromSnapshot(Snapshot s, String amount, String currency, Instant observedAt, String status) {
        var band = s.band();
        // bandは商品とscope種別に属する。通信不能や別操作中でも保存済み単価は表示できる。
        boolean owned = band != null && band.scopeKind() == s.scopeKind() && s.kind() != null
                && band.kind() == (s.kind() == ContractKind.PLAN ? BillingProductKind.PLAN : BillingProductKind.ADDON)
                && Objects.equals(band.key(), s.productKey());
        return BillingScopePriceReconcileResponse.builder().contractId(s.contractId())
                .productKind(s.kind() == null ? null : s.kind().name()).productKey(s.productKey())
                .scopeKind(s.scopeKind().name()).scopeId(s.scopeId()).reason(s.reason()).checkedAt(s.checkedAt())
                .expectedUnitAmount(owned && band.inputAmount() != null ? band.inputAmount().toString() : null)
                .currency(owned ? band.currency() : null).observedUnitAmount(amount).observedCurrency(currency)
                .observedAt(observedAt).status(status).build();
    }

    private BillingScopePriceReconcileResponse fromContract(BillingContractEntity c, BillingPriceBandVersionEntity band) {
        boolean valid = band != null && band.getDeletedAt() == null && band.getScopeKind() == c.getScopeKind()
                && band.getProductKind() == (c.getContractKind() == ContractKind.PLAN ? BillingProductKind.PLAN : BillingProductKind.ADDON)
                && Objects.equals(band.getProductKey(), c.getContractKind() == ContractKind.PLAN ? c.getPlanKey() : c.getFeatureKey());
        return BillingScopePriceReconcileResponse.builder().contractId(c.getId()).productKind(c.getContractKind().name())
                .productKey(c.getContractKind() == ContractKind.PLAN ? c.getPlanKey() : c.getFeatureKey())
                .scopeKind(c.getScopeKind().name()).scopeId(c.getScopeId()).reason(c.getPriceReconcileReason())
                .checkedAt(c.getPriceReconcileCheckedAt()).expectedUnitAmount(valid && band.getInputAmount() != null ? band.getInputAmount().toString() : null)
                .currency(valid ? band.getCurrency() : null).build();
    }
}
