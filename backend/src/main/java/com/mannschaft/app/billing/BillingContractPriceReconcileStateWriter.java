package com.mannschaft.app.billing;

import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.common.BusinessException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.mannschaft.app.billing.BillingContractPriceReconcileService.Outcome;
import static com.mannschaft.app.billing.BillingContractPriceReconcileService.ReconcileResult;

/** 外部観測の前後を独立TXに分け、同じ世代・参照・操作の結果だけを反映する。 */
@Service
@RequiredArgsConstructor
public class BillingContractPriceReconcileStateWriter {
    private static final List<BillingContractChangeStatus> PENDING_CHANGES = List.of(
            BillingContractChangeStatus.PENDING_PAYMENT, BillingContractChangeStatus.REQUIRES_ACTION,
            BillingContractChangeStatus.CREATING_SCHEDULE, BillingContractChangeStatus.SCHEDULED);

    private final BillingContractRepository contracts;
    private final BillingContractPriceReconcileRepository reconcileRepository;
    private final BillingPriceBandVersionRepository bands;
    private final BillingCustomerJpaRepository customers;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingContractOperationRepository operations;
    private final BillingContractChangeRepository changes;
    private final EntityManager entityManager;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /** Entityをトランザクション外へ持ち出さない照合計画。 */
    public record Plan(Snapshot snapshot) {
        public String subscriptionRef() { return snapshot.subscriptionRef(); }
        public boolean observable() {
            return (snapshot.status() == ContractStatus.ACTIVE || snapshot.status() == ContractStatus.PAST_DUE)
                    && snapshot.owned() && snapshot.operationId() == null && !snapshot.pendingChange();
        }
    }

    public record Band(UUID id, Long version, BillingProductKind kind, String key,
            EntitlementScopeKind scopeKind, String priceRef, Long inputAmount, String currency) { }
    public record Customer(UUID id, Long version, String reference, String status,
            EntitlementScopeKind scopeKind, Long scopeId, Instant deletedAt) { }
    /** 最大IDの履歴値と、論理削除を含む全履歴件数。同msのUUID逆順によるABAも検出する。 */
    public record Operation(UUID id, Long version, BillingOperationStatus status, long historyCount) {
        public Operation(UUID id, Long version, BillingOperationStatus status) {
            this(id, version, status, 0L);
        }
    }
    public record Snapshot(UUID contractId, EntitlementScopeKind scopeKind, Long scopeId, Long version,
            UUID bandId, UUID customerId, String subscriptionRef, String customerRef,
            ContractKind kind, String productKey, ContractStatus status, Integer priceJpySnapshot,
            Integer memberCountSnapshot, Short bandNoSnapshot, String reason, Instant checkedAt, Instant requestedAt,
            Band band, Customer customer, Operation latestOperation, UUID operationId, boolean pendingChange,
            UUID initialCardRegistrationId) {
        /** Stripe の観測値は論理所有行ではなく、この契約が実際に使う Customer に照合する。 */
        public String observedCustomerRef() {
            return initialCardRegistrationId == null ? customer.reference() : customerRef;
        }

        boolean owned() {
            return kind != null && customer != null && Objects.equals(customerId, customer.id())
                    && customer.scopeKind() == scopeKind && Objects.equals(customer.scopeId(), scopeId)
                    && customer.deletedAt() == null && "ACTIVE".equals(customer.status())
                    && nonBlank(customer.reference()) && nonBlank(subscriptionRef)
                    && (initialCardRegistrationId == null
                        ? customerRef == null || Objects.equals(customerRef, customer.reference())
                        : nonBlank(customerRef) && !Objects.equals(customerRef, customer.reference()))
                    && band != null && band.scopeKind() == scopeKind
                    && Objects.equals(productKey, band.key())
                    && Objects.equals(kind == ContractKind.PLAN ? BillingProductKind.PLAN : BillingProductKind.ADDON,
                            band.kind())
                    && nonBlank(band.priceRef()) && band.inputAmount() != null && nonBlank(band.currency());
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public Plan begin(UUID contractId, Long expectedVersion) {
        return beginPlan(contractId, expectedVersion, null, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public Plan begin(UUID contractId, Long expectedVersion,
            EntitlementScopeKind expectedScopeKind, Long expectedScopeId) {
        if (expectedScopeKind == null || expectedScopeId == null) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        return beginPlan(contractId, expectedVersion, expectedScopeKind, expectedScopeId);
    }

    private Plan beginPlan(UUID contractId, Long expectedVersion,
            EntitlementScopeKind expectedScopeKind, Long expectedScopeId) {
        BillingContractEntity contract = contracts.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (expectedScopeKind != null && (contract.getScopeKind() != expectedScopeKind
                || !Objects.equals(contract.getScopeId(), expectedScopeId))) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        if (expectedVersion != null && !Objects.equals(expectedVersion, contract.getVersion())) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        return new Plan(snapshot(contract));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public ReconcileResult complete(Plan plan, BillingPriceObservationGateway.Observation observation) {
        Snapshot expected = plan.snapshot();
        // 新規販売と同じcustomer→対象契約の順序。外部通信中はどちらも保持しない。
        // 既存のcontract→customer FK検査を待ち合わないよう対象契約はNOWAITで取得する。
        contracts.lockPriceReconcileScope(expected.scopeKind().name(), expected.scopeId());
        BillingContractEntity contract;
        try {
            contract = contracts.findByIdForPriceReconcileNowait(expected.contractId())
                    .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        } catch (RuntimeException failure) {
            throw BillingContractPriceHoldGuard.mapNowaitFailure(failure);
        }
        entityManager.refresh(contract, LockModeType.PESSIMISTIC_WRITE);
        Snapshot current = snapshot(contract);
        if (!expected.equals(current)) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        Outcome outcome = classify(current, observation);
        String reason = outcome == Outcome.MISMATCHED ? mismatchReason(observation)
                : outcome == Outcome.MATCHED ? null : contract.getPriceReconcileReason();
        boolean firstHold = contract.getPriceReconcileReason() == null && reason != null;
        Instant checkedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        // 同時刻の再検査でも新しい確認を識別する。正常一致だけで既存previewを失効させない。
        if (contract.getPriceReconcileCheckedAt() != null
                && !checkedAt.isAfter(contract.getPriceReconcileCheckedAt())) {
            checkedAt = contract.getPriceReconcileCheckedAt().plus(1, ChronoUnit.MICROS);
        }
        Instant requestedAt = outcome == Outcome.INDETERMINATE ? expected.requestedAt() : null;
        int updated = reconcileRepository.complete(contract.getId(), expected.version(), expected.reason(),
                expected.checkedAt(), expected.requestedAt(), reason, checkedAt, requestedAt);
        if (updated != 1) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        // 専用UPDATEでclearされたEntityも、戻り値と同じ確認結果を示す（通常saveでは更新しない）。
        contract.setPriceReconcileReason(reason);
        contract.setPriceReconcileCheckedAt(checkedAt);
        contract.setPriceReconcileRequestedAt(requestedAt);
        if (firstHold) {
            events.publishEvent(new BillingContractPriceHoldEvent(contract.getId(), contract.getScopeKind(),
                    contract.getScopeId(), reason, checkedAt));
        }
        BillingPriceObservationGateway.Item item = outcome != Outcome.INDETERMINATE && observation != null && observation.items().size() == 1
                ? observation.items().getFirst() : null;
        return new ReconcileResult(contract.getId(), contract.getVersion(), reason, checkedAt, outcome,
                item == null ? null : item.unitAmountDecimal(), item == null ? null : item.currency());
    }

    static Outcome classify(Snapshot snapshot, BillingPriceObservationGateway.Observation observation) {
        if ((snapshot.status() != ContractStatus.ACTIVE && snapshot.status() != ContractStatus.PAST_DUE)
                || !snapshot.owned() || snapshot.operationId() != null || snapshot.pendingChange()
                || observation == null || !observation.itemsComplete()
                || observation.pendingChange() != BillingPriceObservationGateway.PendingChange.NO
                || !Objects.equals(snapshot.subscriptionRef(), observation.subscriptionRef())
                || !Objects.equals(snapshot.observedCustomerRef(), observation.customerRef())) {
            return Outcome.INDETERMINATE;
        }
        if (observation.items().size() != 1) {
            return Outcome.MISMATCHED;
        }
        BillingPriceObservationGateway.Item item = observation.items().getFirst();
        if (!nonBlank(item.priceRef()) || item.unitAmountDecimal() == null || !nonBlank(item.currency())) {
            return Outcome.INDETERMINATE;
        }
        Band band = snapshot.band();
        return Objects.equals(band.priceRef(), item.priceRef())
                && BigDecimal.valueOf(band.inputAmount()).compareTo(item.unitAmountDecimal()) == 0
                && band.currency().equalsIgnoreCase(item.currency()) ? Outcome.MATCHED : Outcome.MISMATCHED;
    }

    private Snapshot snapshot(BillingContractEntity contract) {
        Band band = contract.getPriceBandVersionId() == null ? null
                : bands.findByIdAndDeletedAtIsNull(contract.getPriceBandVersionId()).map(b -> new Band(
                        b.getId(), b.getLockVersion(), b.getProductKind(), b.getProductKey(), b.getScopeKind(),
                        b.getStripePriceRef(), b.getInputAmount(), b.getCurrency())).orElse(null);
        Customer customer = contract.getBillingCustomerId() == null ? null
                : customers.findById(contract.getBillingCustomerId())
                        .filter(row -> acceptsLogicalOwner(contract, row)).map(this::customer).orElse(null);
        long historyCount = operations.countByContractId(contract.getId());
        Operation operation = operations.findFirstByContractIdOrderByIdDesc(contract.getId())
                .map(o -> new Operation(o.getId(), o.getVersion(), o.getStatus(), historyCount))
                .orElse(new Operation(null, null, null, historyCount));
        UUID pointer = pointers.findById(contract.getId())
                .map(ActiveBillingContractOperationPointerEntity::getOperationId).orElse(null);
        boolean pending = changes.existsByContractIdAndStatusInAndDeletedAtIsNull(contract.getId(), PENDING_CHANGES);
        return new Snapshot(contract.getId(), contract.getScopeKind(), contract.getScopeId(), contract.getVersion(),
                contract.getPriceBandVersionId(), contract.getBillingCustomerId(), contract.getPspSubscriptionRef(),
                contract.getPspCustomerRef(), contract.getContractKind(),
                contract.getContractKind() == ContractKind.PLAN ? contract.getPlanKey() : contract.getFeatureKey(),
                contract.getStatus(), contract.getPriceJpySnapshot(), contract.getMemberCountSnapshot(),
                contract.getBandNoSnapshot(), contract.getPriceReconcileReason(), contract.getPriceReconcileCheckedAt(),
                contract.getPriceReconcileRequestedAt(),
                band, customer, operation, pointer, pending, contract.getInitialCardRegistrationId());
    }

    private boolean acceptsLogicalOwner(BillingContractEntity contract, BillingCustomerEntity customer) {
        if (contract.getInitialCardRegistrationId() == null) {
            return true;
        }
        if ((contract.getScopeKind() != EntitlementScopeKind.TEAM && contract.getScopeKind() != EntitlementScopeKind.ORG)
                || contract.getHandoverRequestId() == null || !nonBlank(contract.getPspCustomerRef())
                || !Objects.equals(contract.getOrganizationId(), customer.getOrganizationId())) {
            return false;
        }
        var candidates = contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(
                contract.getPspCustomerRef());
        return candidates.size() == 1 && contract.getId().equals(candidates.getFirst().getId());
    }

    private Customer customer(BillingCustomerEntity customer) {
        return new Customer(customer.getId(), customer.getVersion(), customer.getPspCustomerRef(), customer.getStatus(),
                customer.getScopeKind(), customer.getScopeId(), customer.getDeletedAt());
    }

    private static String mismatchReason(BillingPriceObservationGateway.Observation observation) {
        return observation.items().isEmpty() ? "ITEM_NOT_FOUND"
                : observation.items().size() > 1 ? "ITEM_AMBIGUOUS" : "ITEM_MISMATCH";
    }

    private static boolean nonBlank(String value) { return value != null && !value.isBlank(); }
}
