package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import jakarta.persistence.EntityManager;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 別接続の停止・解除・販売を、モックを使わず実MySQLのロックと永続結果で確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingContractPriceHoldConcurrencyIT extends AbstractMySqlIntegrationTest {
    @Autowired private BillingContractRepository contracts;
    @Autowired private TransactionTemplate transactions;
    @Autowired private BillingCustomerJpaRepository customers;
    @Autowired private BillingContractPriceReconcileStateWriter writer;
    @Autowired private BillingContractOperationSagaService saga;
    @Autowired private EntityManager entityManager;
    @Autowired private BillingPriceHoldQueryRepository holdQueries;
    @Autowired private BillingContractPriceReconcileRepository reconcileRepository;
    @Autowired private BillingContractPriceReconcileRequestRecorder recorder;
    @Autowired private BillingPriceVersionRepository versions;
    @Autowired private BillingPriceBandVersionRepository bands;
    @Autowired private PlanRepository plans;
    private final List<UUID> ownedVersions = new ArrayList<>();
    private final List<UUID> ownedBands = new ArrayList<>();
    private final List<String> ownedPlans = new ArrayList<>();
    private final List<UUID> ownedCustomers = Collections.synchronizedList(new ArrayList<>());
    private final List<UUID> ownedIds = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void cleanup() {
        transactions.executeWithoutResult(tx -> {
            contracts.deleteAllById(ownedIds);
            contracts.flush();
            customers.deleteAllById(ownedCustomers);
            customers.flush();
            bands.deleteAllById(ownedBands);
            bands.flush();
            versions.deleteAllById(ownedVersions);
            versions.flush();
            plans.deleteAllById(ownedPlans);
        });
    }

    @Test
    void committedHoldBlocksWaitingSaleAndDoesNotBlockOtherScope() throws Exception {
        long scope = uniqueScope();
        var anchor = insert(scope, null);
        var target = insert(scope, null);
        long otherScope = uniqueScope();
        insert(otherScope, null);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var stop = executor.submit(() -> transactions.executeWithoutResult(tx -> {
                contracts.lockPriceReconcileScope("USER", scope);
                var contract = contracts.findByIdForUpdate(target).orElseThrow();
                setHold(contract, "ITEM_MISMATCH");
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var sale = executor.submit(() -> {
                entered.countDown();
                return transactions.execute(tx -> {
                    BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope);
                    return true;
                });
            });
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> sale.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                transactions.executeWithoutResult(tx -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                        contracts, EntitlementScopeKind.USER, otherScope));
            } finally {
                release.countDown();
            }
            stop.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> sale.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
        }
        assertThat(contracts.findById(target).orElseThrow().getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(contracts.findById(anchor).orElseThrow().getPriceReconcileReason()).isNull();
    }

    @Test
    void clearingOneHoldKeepsAnotherContractHoldAndFinalClearReopensScope() {
        long scope = uniqueScope();
        UUID first = insert(scope, "ITEM_MISMATCH");
        UUID second = insert(scope, "ITEM_NOT_FOUND");
        clear(first, scope);
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx ->
                BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope)))
                .isInstanceOf(BusinessException.class);
        clear(second, scope);
        transactions.executeWithoutResult(tx -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                contracts, EntitlementScopeKind.USER, scope));
    }

    @Test
    void logicalDeletionOfCustomerKeepsTheUniqueScopeAnchor() {
        long scope = uniqueScope();
        insert(scope, "ITEM_MISMATCH");
        transactions.executeWithoutResult(tx -> {
            var customer = customers.findByScopeKindAndScopeId(EntitlementScopeKind.USER, scope).orElseThrow();
            customer.setDeletedAt(Instant.now());
            customers.saveAndFlush(customer);
        });
        transactions.executeWithoutResult(tx -> assertThat(contracts.lockPriceReconcileScope("USER", scope))
                .isPresent());
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx ->
                BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void nowaitConflictRollsBackAndReleasesCustomerForExistingContractFirstWriter() throws Exception {
        long scope = uniqueScope();
        UUID target = insert(scope, "ITEM_MISMATCH");
        var plan = writer.begin(target, 0L);
        var locked = new CountDownLatch(1);
        var customerRead = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var existingWriter = executor.submit(() -> transactions.executeWithoutResult(tx -> {
                contracts.findByIdForUpdate(target).orElseThrow();
                locked.countDown();
                await(customerRead);
                // 既存Sagaのoperation INSERTが必要とするcustomer側FK共有ロックと同じ順序。
                entityManager.createNativeQuery("SELECT version FROM billing_customers "
                                + "WHERE scope_kind = 'USER' AND scope_id = :scope FOR SHARE")
                        .setParameter("scope", scope).getSingleResult();
                await(release);
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            try {
                var reconcile = executor.submit(() -> writer.complete(plan, null));
                assertThatThrownBy(() -> reconcile.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(BusinessException.class);
                var sale = executor.submit(() -> transactions.executeWithoutResult(tx ->
                        BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                                contracts, EntitlementScopeKind.USER, scope)));
                assertThatThrownBy(() -> sale.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(BusinessException.class);
            } finally {
                customerRead.countDown();
                release.countDown();
            }
            existingWriter.get(5, TimeUnit.SECONDS);
        }
        assertThat(contracts.findById(target).orElseThrow().getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(contracts.findById(target).orElseThrow().getVersion()).isZero();
    }

    @Test
    void legacyScopeWithoutCustomerOrHoldCanStartItsFirstReservation() {
        long scope = uniqueScope();
        assertThat(customers.findByScopeKindAndScopeId(EntitlementScopeKind.USER, scope)).isEmpty();
        transactions.executeWithoutResult(tx -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                contracts, EntitlementScopeKind.USER, scope));
    }

    @Test
    void endedPendingAndDeletedHoldHistoryDoesNotBlockNewSale() {
        for (var status : List.of(ContractStatus.CANCELLED, ContractStatus.EXPIRED,
                ContractStatus.PENDING, ContractStatus.PENDING_HANDOVER)) {
            long scope = uniqueScope();
            UUID id = insert(scope, "ITEM_MISMATCH");
            transactions.executeWithoutResult(tx -> {
                var contract = contracts.findById(id).orElseThrow();
                contract.setStatus(status);
                contracts.saveAndFlush(contract);
            });
            transactions.executeWithoutResult(tx -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                    contracts, EntitlementScopeKind.USER, scope));
            assertThat(contracts.findById(id).orElseThrow().getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
        }
        long scope = uniqueScope();
        UUID id = insert(scope, "ITEM_MISMATCH");
        transactions.executeWithoutResult(tx -> {
            var contract = contracts.findById(id).orElseThrow();
            contract.setDeletedAt(LocalDateTime.now());
            contracts.saveAndFlush(contract);
        });
        transactions.executeWithoutResult(tx -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                contracts, EntitlementScopeKind.USER, scope));
    }

    @Test
    void currentHoldQueriesFilterStatesIdsAndBoundTheBatch() {
        UUID active = insert(uniqueScope(), "ITEM_MISMATCH");
        UUID pastDue = insert(uniqueScope(), "ITEM_NOT_FOUND");
        UUID cancelled = insert(uniqueScope(), "ITEM_MISMATCH");
        UUID pending = insert(uniqueScope(), "ITEM_MISMATCH");
        UUID deleted = insert(uniqueScope(), "ITEM_MISMATCH");
        transactions.executeWithoutResult(tx -> {
            contracts.findById(pastDue).orElseThrow().setStatus(ContractStatus.PAST_DUE);
            contracts.findById(cancelled).orElseThrow().setStatus(ContractStatus.CANCELLED);
            contracts.findById(pending).orElseThrow().setStatus(ContractStatus.PENDING_HANDOVER);
            contracts.findById(deleted).orElseThrow().setDeletedAt(LocalDateTime.now());
            contracts.flush();
        });
        var filtered = holdQueries.findHolds(active, PageRequest.of(0, 10));
        assertThat(filtered.getTotalElements()).isEqualTo(1);
        assertThat(filtered.getContent()).extracting(BillingContractEntity::getId).containsExactly(active);
        assertThat(holdQueries.findHolds(cancelled, PageRequest.of(0, 10))).isEmpty();
        var page = holdQueries.findHolds(null, PageRequest.of(0, 1));
        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getTotalElements()).isEqualTo(2);
        assertThat(holdQueries.findReconcileTargets(PageRequest.of(0, 1)))
                .hasSize(1).containsAnyOf(active, pastDue);
        assertThat(holdQueries.findReconcileTargets(PageRequest.of(0, 10)))
                .containsExactlyInAnyOrder(active, pastDue);
    }

    @Test
    void differentScopeFirstReservationsDoNotShareAnAbsentHoldGap() throws Exception {
        long firstScope = uniqueScope();
        long secondScope = uniqueScope();
        UUID firstCustomer = ensureCustomer(firstScope);
        UUID secondCustomer = ensureCustomer(secondScope);
        var checked = new CountDownLatch(2);
        var insert = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> reserveAfterCheck(firstScope, firstCustomer, checked, insert));
            var second = executor.submit(() -> reserveAfterCheck(secondScope, secondCustomer, checked, insert));
            try {
                assertThat(checked.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                insert.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isNotNull();
            assertThat(second.get(5, TimeUnit.SECONDS)).isNotNull();
        }
    }

    @Test
    void legacyReservationStartedBeforeCustomerCreationIsNotStoppedRetroactively() throws Exception {
        long scope = uniqueScope();
        transactions.executeWithoutResult(tx -> {
            var legacy = contracts.saveAndFlush(BillingContractEntity.builder()
                    .scopeKind(EntitlementScopeKind.USER).scopeId(scope).contractKind(ContractKind.ADDON)
                    .featureKey("legacy_hold_fixture").status(ContractStatus.ACTIVE)
                    .contractedAt(LocalDateTime.now()).version(0L).build());
            ownedIds.add(legacy.getId());
        });
        var checked = new CountDownLatch(1);
        var insert = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var earlier = executor.submit(() -> reserveAfterCheck(scope, null, checked, insert));
            try {
                assertThat(checked.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(customers.findByScopeKindAndScopeId(EntitlementScopeKind.USER, scope)).isEmpty();
                // 先に開始済みの旧予約を遡って止めず、Customer作成後の停止は次の予約から効く。
                insert(scope, "ITEM_MISMATCH");
            } finally {
                insert.countDown();
            }
            assertThat(earlier.get(5, TimeUnit.SECONDS)).isNotNull();
        }
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx ->
                BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope)))
                .isInstanceOf(BusinessException.class);
    }

    private UUID reserveAfterCheck(long scope, UUID customerId, CountDownLatch checked, CountDownLatch insert) {
        TransactionTemplate sale = new TransactionTemplate(transactions.getTransactionManager(), transactions);
        sale.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return sale.execute(tx -> {
            BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope);
            checked.countDown();
            await(insert);
            var contract = contracts.saveAndFlush(BillingContractEntity.builder()
                    .scopeKind(EntitlementScopeKind.USER).scopeId(scope).contractKind(ContractKind.PLAN)
                    .planKey("FULL").status(ContractStatus.PENDING).billingCustomerId(customerId)
                    .contractedAt(LocalDateTime.now()).version(0L).build());
            ownedIds.add(contract.getId());
            return contract.getId();
        });
    }

    private UUID ensureCustomer(long scope) {
        return transactions.execute(tx -> {
            var created = customers.saveAndFlush(BillingCustomerEntity.builder()
                    .scopeKind(EntitlementScopeKind.USER).scopeId(scope).status("ACTIVE")
                    .pspCustomerRef("cus_hold_" + UUID.randomUUID()).version(0L).provisionAttempts(0)
                    .createdAt(Instant.now()).updatedAt(Instant.now()).build());
            ownedCustomers.add(created.getId());
            return created.getId();
        });
    }

    @ParameterizedTest
    @EnumSource(value = BillingOperationKind.class, names = {"PLAN_CHANGE", "MEMBER_REPRICE"})
    void monetaryReservationRefreshesOldManagedContractAfterConcurrentHold(BillingOperationKind kind) {
        UUID id = insert(uniqueScope(), null);
        transactions.executeWithoutResult(tx -> {
            var stale = contracts.findById(id).orElseThrow();
            assertThat(stale.getBillingCustomerId()).isNotNull(); // prepared=nullとなる既存Customer経路。
            assertThat(stale.getPriceReconcileReason()).isNull();
            TransactionTemplate independent = new TransactionTemplate(transactions.getTransactionManager(), transactions);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(inner -> setHold(contracts.findById(id).orElseThrow(), "ITEM_MISMATCH"));
            // 専用3列更新は業務versionを進めず、外側のL1も書き換えない。
            assertThat(stale.getVersion()).isZero();
            assertThat(stale.getPriceReconcileReason()).isNull();
            assertThatThrownBy(() -> saga.reserve(new BillingContractOperationSagaService.ReserveCommand(
                    id, kind, 0L, BillingOperationActorKind.SYSTEM, null, "0".repeat(64))))
                    .isInstanceOfSatisfying(BusinessException.class,
                            failure -> assertThat(failure.getErrorCode()).isEqualTo(EntitlementErrorCode.PRICE_NOT_SELLABLE));
            tx.setRollbackOnly(); // REQUIRED参加のSaga拒否後は、呼出元も予約TXを破棄する。
        });
        assertThat(contracts.findById(id).orElseThrow().getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
    }

    @Test
    void recorderCommitsBeforeOuterRollbackAndMarkerOnlyBacklogSurvives() {
        UUID id = insert(uniqueScope(), null);
        qualify(id);
        transactions.executeWithoutResult(tx -> {
            contracts.findById(id).orElseThrow(); // 外側はまだ行ロックを取らない。
            assertThat(recorder.record(id)).isTrue();
            tx.setRollbackOnly();
        });
        var stored = contracts.findById(id).orElseThrow();
        assertThat(stored.getPriceReconcileRequestedAt()).isNotNull();
        assertThat(stored.getPriceReconcileReason()).isNull();
        assertThat(holdQueries.findHolds(id, PageRequest.of(0, 10))).isEmpty();
        assertThat(holdQueries.findReconcileTargets(PageRequest.of(0, 10))).contains(id);
    }

    @Test
    void ordinarySaveFromOldSnapshotKeepsAllThreeDedicatedColumns() {
        long scope = uniqueScope();
        UUID id = insert(scope, null);
        qualify(id);
        transactions.executeWithoutResult(tx -> {
            var stale = contracts.findById(id).orElseThrow();
            TransactionTemplate independent = new TransactionTemplate(transactions.getTransactionManager(), transactions);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(inner -> {
                var current = contracts.findById(id).orElseThrow();
                setHold(current, "ITEM_MISMATCH");
                assertThat(reconcileRepository.request(id, Instant.now().truncatedTo(ChronoUnit.MICROS))).isEqualTo(1);
            });
            stale.setStatus(ContractStatus.PAST_DUE); // 通常の請求結果saveに相当する。
            contracts.saveAndFlush(stale);
        });
        var stored = contracts.findById(id).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        assertThat(stored.getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(stored.getPriceReconcileCheckedAt()).isNotNull();
        assertThat(stored.getPriceReconcileRequestedAt()).isNotNull();
        assertThat(stored.getVersion()).isZero();
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx ->
                BillingContractPriceHoldGuard.requireScopeSaleAllowed(contracts, EntitlementScopeKind.USER, scope)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void confirmedOutcomesConsumeOnlyObservedMarkerAndUnknownReadRetainsIt() {
        UUID id = insert(uniqueScope(), null);
        String price = qualify(id);
        assertThat(recorder.record(id)).isTrue();
        var plan = writer.begin(id, 0L);
        var snapshot = plan.snapshot();
        var matching = new BillingPriceObservationGateway.Observation(snapshot.subscriptionRef(),
                snapshot.customer().reference(), List.of(new BillingPriceObservationGateway.Item(
                        price, BigDecimal.valueOf(1000), "jpy")), true, BillingPriceObservationGateway.PendingChange.NO);
        assertThat(writer.complete(plan, matching).outcome())
                .isEqualTo(BillingContractPriceReconcileService.Outcome.MATCHED);
        assertThat(contracts.findById(id).orElseThrow().getPriceReconcileRequestedAt()).isNull();
        assertThat(recorder.record(id)).isTrue();
        var wrong = new BillingPriceObservationGateway.Observation(snapshot.subscriptionRef(),
                snapshot.customer().reference(), List.of(new BillingPriceObservationGateway.Item(
                        "price_wrong", BigDecimal.valueOf(1000), "jpy")), true,
                BillingPriceObservationGateway.PendingChange.NO);
        assertThat(writer.complete(writer.begin(id, 0L), wrong).outcome())
                .isEqualTo(BillingContractPriceReconcileService.Outcome.MISMATCHED);
        assertThat(contracts.findById(id).orElseThrow().getPriceReconcileRequestedAt()).isNull();
        assertThat(recorder.record(id)).isTrue();
        Instant retained = contracts.findById(id).orElseThrow().getPriceReconcileRequestedAt();
        writer.complete(writer.begin(id, 0L), null);
        var stored = contracts.findById(id).orElseThrow();
        assertThat(stored.getPriceReconcileRequestedAt()).isEqualTo(retained);
        assertThat(stored.getPriceReconcileReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(stored.getVersion()).isZero();
    }

    @Test
    void sameClockRequestAdvancesMarkerAndStaleObservationCannotConsumeNewRequest() {
        UUID id = insert(uniqueScope(), null);
        qualify(id);
        Instant sameClock = Instant.parse("2026-12-20T00:00:00Z");
        transactions.executeWithoutResult(tx -> assertThat(reconcileRepository.request(id, sameClock)).isEqualTo(1));
        var earlier = writer.begin(id, 0L);
        transactions.executeWithoutResult(tx -> assertThat(reconcileRepository.request(id, sameClock)).isEqualTo(1));
        Instant newer = contracts.findById(id).orElseThrow().getPriceReconcileRequestedAt();
        assertThat(newer).isEqualTo(sameClock.plus(1, ChronoUnit.MICROS));
        assertThatThrownBy(() -> writer.complete(earlier, null)).isInstanceOf(BusinessException.class);
        assertThat(contracts.findById(id).orElseThrow().getPriceReconcileRequestedAt()).isEqualTo(newer);
    }

    private String qualify(UUID id) {
        return transactions.execute(tx -> {
            String key = "hold_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            plans.saveAndFlush(PlanEntity.builder().planKey(key).displayNameKey("hold.test.name")
                    .descriptionKey("hold.test.description").baseMonthlyPriceJpy(1000)
                    .sortOrder(0).enabled(true).build());
            ownedPlans.add(key);
            var version = versions.saveAndFlush(BillingPriceVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey(key).scopeKind(EntitlementScopeKind.USER)
                    .catalogRevision("hold-marker-test").revisionNo(1L).status(BillingPriceVersionStatus.RETIRED)
                    .effectiveFrom(Instant.EPOCH).provisionAttempts(0)
                    .creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build());
            ownedVersions.add(version.getId());
            String price = "price_hold_" + UUID.randomUUID();
            var band = bands.saveAndFlush(BillingPriceBandVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey(key).scopeKind(EntitlementScopeKind.USER)
                    .priceVersionId(version.getId()).bandNo(1).minMembers(1).currency("jpy").stripePriceRef(price)
                    .inputAmount(1000L).taxBehavior(BillingTaxBehavior.INCLUSIVE).taxCodeSnapshot("TEST")
                    .taxMasterSnapshot("{}").amountExcludingTax(1000L).taxAmount(0L).amountIncludingTax(1000L)
                    .taxRateBasisPoints(0).taxNameSnapshot("試験税").includedInPrice(true)
                    .effectiveFrom(Instant.EPOCH).status(BillingPriceVersionStatus.RETIRED)
                    .creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build());
            ownedBands.add(band.getId());
            var contract = contracts.findById(id).orElseThrow();
            contract.setPlanKey(key);
            contract.setPriceBandVersionId(band.getId());
            contracts.saveAndFlush(contract);
            return price;
        });
    }

    private void setHold(BillingContractEntity contract, String reason) {
        assertThat(reconcileRepository.complete(contract.getId(), contract.getVersion(),
                contract.getPriceReconcileReason(), contract.getPriceReconcileCheckedAt(),
                contract.getPriceReconcileRequestedAt(), reason, Instant.now().truncatedTo(ChronoUnit.MICROS),
                contract.getPriceReconcileRequestedAt())).isEqualTo(1);
    }

    private void clear(UUID id, long scope) {
        transactions.executeWithoutResult(tx -> {
            contracts.lockPriceReconcileScope("USER", scope);
            var contract = contracts.findByIdForUpdate(id).orElseThrow();
            setHold(contract, null);
        });
    }

    private UUID insert(long scope, String reason) {
        UUID id = transactions.execute(tx -> {
            var customer = customers.findByScopeKindAndScopeId(EntitlementScopeKind.USER, scope).orElseGet(() -> {
                var created = customers.saveAndFlush(BillingCustomerEntity.builder()
                        .scopeKind(EntitlementScopeKind.USER).scopeId(scope).status("ACTIVE")
                        .pspCustomerRef("cus_hold_" + UUID.randomUUID()).version(0L).provisionAttempts(0)
                    .createdAt(Instant.now()).updatedAt(Instant.now()).build());
                ownedCustomers.add(created.getId());
                return created;
            });
            return contracts.saveAndFlush(BillingContractEntity.builder()
                    .scopeKind(EntitlementScopeKind.USER).scopeId(scope).contractKind(ContractKind.PLAN)
                    .billingCustomerId(customer.getId()).planKey("FULL").status(ContractStatus.ACTIVE)
                    .pspSubscriptionRef("sub_hold_" + UUID.randomUUID())
                    .contractedAt(LocalDateTime.now()).priceReconcileReason(reason).version(0L).build()).getId();
        });
        ownedIds.add(id);
        return id;
    }

    private long uniqueScope() { return UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE; }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("ロック解放の待機が期限を超えた");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
