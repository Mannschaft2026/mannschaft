package com.mannschaft.app.billing;

import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.common.BusinessException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.mannschaft.app.billing.BillingContractPriceReconcileService.Outcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingContractPriceReconcileStateWriterTest {
    @Mock private BillingContractRepository contracts;
    @Mock private BillingContractPriceReconcileRepository reconcileRepository;
    @Mock private BillingPriceBandVersionRepository bands;
    @Mock private BillingCustomerJpaRepository customers;
    @Mock private ActiveBillingContractOperationPointerRepository pointers;
    @Mock private BillingContractOperationRepository operations;
    @Mock private BillingContractChangeRepository changes;
    @Mock private EntityManager entityManager;
    @Mock private ApplicationEventPublisher events;

    private final Instant now = Instant.parse("2026-12-20T23:00:00Z");
    private BillingContractPriceReconcileStateWriter writer;
    private BillingContractEntity contract;
    private BillingCustomerEntity customer;
    private BillingPriceBandVersionEntity band;

    @BeforeEach
    void setUp() {
        writer = new BillingContractPriceReconcileStateWriter(contracts, reconcileRepository, bands, customers, pointers, operations,
                changes, entityManager, events, Clock.fixed(now, ZoneOffset.UTC));
        lenient().when(reconcileRepository.complete(any(), anyLong(), any(), any(), any(), any(), any(), any()))
                .thenReturn(1);
        UUID customerId = UUID.randomUUID();
        UUID bandId = UUID.randomUUID();
        contract = BillingContractEntity.builder().id(UUID.randomUUID())
                .scopeKind(EntitlementScopeKind.TEAM).scopeId(5L).version(3L)
                .contractKind(ContractKind.PLAN).planKey("FULL").status(ContractStatus.ACTIVE)
                .billingCustomerId(customerId).priceBandVersionId(bandId)
                .pspCustomerRef("cus_own").pspSubscriptionRef("sub_own").build();
        customer = BillingCustomerEntity.builder().id(customerId).scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(5L).version(0L).status("ACTIVE").pspCustomerRef("cus_own").build();
        band = BillingPriceBandVersionEntity.builder().id(bandId).lockVersion(1L)
                .productKind(BillingProductKind.PLAN).productKey("FULL").scopeKind(EntitlementScopeKind.TEAM)
                .stripePriceRef("price_old").inputAmount(3000L).currency("jpy")
                .status(BillingPriceVersionStatus.RETIRED).build();
        when(contracts.findByIdAndDeletedAtIsNull(contract.getId())).thenReturn(Optional.of(contract));
        when(bands.findByIdAndDeletedAtIsNull(bandId)).thenReturn(Optional.of(band));
        when(customers.findById(customerId)).thenReturn(Optional.of(customer));
    }

    @Test
    void dedicatedContractUsesExactStripeCustomerAndLogicalScope() {
        contract.setInitialCardRegistrationId(UUID.randomUUID());
        contract.setHandoverRequestId(UUID.randomUUID());
        contract.setPspCustomerRef("cus_dedicated");
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull("cus_dedicated"))
                .thenReturn(List.of(contract));
        var correct = new BillingPriceObservationGateway.Observation("sub_own", "cus_dedicated",
                List.of(item("price_old", "3000")), true, BillingPriceObservationGateway.PendingChange.NO);
        assertThat(writer.begin(contract.getId(), 3L).observable()).isTrue();
        assertThat(classify(correct)).isEqualTo(Outcome.MATCHED);
        assertThat(classify(observation("price_old", "3000"))).isEqualTo(Outcome.INDETERMINATE);
        customer.setScopeId(99L);
        assertThat(classify(correct)).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void savedRetiredBandStillMatchesWithoutUsingCurrentSalePrice() {
        assertThat(classify(observation("price_old", "3000.00"))).isEqualTo(Outcome.MATCHED);
        assertThat(classify(observation("price_new", "3500"))).isEqualTo(Outcome.MISMATCHED);
    }

    @Test
    void zeroAndMultipleItemsAreConfirmedMismatch() {
        assertThat(classify(observation(List.of(), true, BillingPriceObservationGateway.PendingChange.NO)))
                .isEqualTo(Outcome.MISMATCHED);
        assertThat(classify(observation(List.of(item("price_old", "3000"), item("price_old", "3000")), true,
                BillingPriceObservationGateway.PendingChange.NO))).isEqualTo(Outcome.MISMATCHED);
    }

    @Test
    void ownershipIncompleteReadAndPendingChangesNeverMatch() {
        var correct = observation("price_old", "3000");
        assertThat(classify(new BillingPriceObservationGateway.Observation("sub_other", "cus_own",
                correct.items(), true, BillingPriceObservationGateway.PendingChange.NO)))
                .isEqualTo(Outcome.INDETERMINATE);
        assertThat(classify(new BillingPriceObservationGateway.Observation("sub_own", "cus_other",
                correct.items(), true, BillingPriceObservationGateway.PendingChange.NO)))
                .isEqualTo(Outcome.INDETERMINATE);
        assertThat(classify(observation(correct.items(), false, BillingPriceObservationGateway.PendingChange.NO)))
                .isEqualTo(Outcome.INDETERMINATE);
        for (var pending : List.of(BillingPriceObservationGateway.PendingChange.YES,
                BillingPriceObservationGateway.PendingChange.UNKNOWN)) {
            assertThat(classify(observation(correct.items(), true, pending))).isEqualTo(Outcome.INDETERMINATE);
        }
        customer.setScopeId(99L);
        assertThat(classify(correct)).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void localPendingOperationAndScheduledChangeCannotClearHold() {
        var correct = observation("price_old", "3000");
        when(pointers.findById(contract.getId())).thenReturn(Optional.of(
                ActiveBillingContractOperationPointerEntity.builder().contractId(contract.getId())
                        .operationId(UUID.randomUUID()).build()));
        assertThat(classify(correct)).isEqualTo(Outcome.INDETERMINATE);
        when(pointers.findById(contract.getId())).thenReturn(Optional.empty());
        when(changes.existsByContractIdAndStatusInAndDeletedAtIsNull(any(), any())).thenReturn(true);
        assertThat(classify(correct)).isEqualTo(Outcome.INDETERMINATE);
    }

    @Test
    void firstMismatchPersistsHoldAndPublishesOnlyOnceThenExactRecheckClears() {
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        var result = writer.complete(writer.begin(contract.getId(), 3L), observation("price_wrong", "3000"));
        assertThat(result.reason()).isEqualTo("ITEM_MISMATCH");
        assertThat(result.checkedAt()).isEqualTo(now);
        assertThat(result.version()).isEqualTo(3L);
        verify(events).publishEvent(any(BillingContractPriceHoldEvent.class));
        clearInvocations(events);
        writer.complete(writer.begin(contract.getId(), 3L), observation("price_wrong", "3000"));
        verify(events, never()).publishEvent(any(BillingContractPriceHoldEvent.class));
        var recovered = writer.complete(writer.begin(contract.getId(), 3L), observation("price_old", "3000"));
        assertThat(recovered.reason()).isNull();
        assertThat(recovered.outcome()).isEqualTo(Outcome.MATCHED);
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.ACTIVE);
    }

    @Test
    void failedReadKeepsHoldAndUpdatesCheckedAt() {
        contract.setPriceReconcileReason("ITEM_MISMATCH");
        contract.setPriceReconcileRequestedAt(now.minusSeconds(10));
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        var result = writer.complete(writer.begin(contract.getId(), 3L), null);
        assertThat(result.outcome()).isEqualTo(Outcome.INDETERMINATE);
        assertThat(result.reason()).isEqualTo("ITEM_MISMATCH");
        assertThat(result.checkedAt()).isEqualTo(now);
        assertThat(result.version()).isEqualTo(3L);
        assertThat(contract.getPriceReconcileRequestedAt()).isEqualTo(now.minusSeconds(10));
    }

    @Test
    void normalMatchKeepsPreviewVersionAndSameClockStillRejectsOlderObservation() {
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        var result = writer.complete(writer.begin(contract.getId(), 3L), observation("price_old", "3000"));
        assertThat(result.version()).isEqualTo(3L);
        var before = writer.begin(contract.getId(), 3L);
        var result2 = writer.complete(before, observation("price_old", "3000"));
        assertThat(result2.version()).isEqualTo(3L);
        assertThat(result2.checkedAt()).isAfter(result.checkedAt());
        assertThatThrownBy(() -> writer.complete(before, observation("price_wrong", "3000")))
                .isInstanceOf(BusinessException.class);
        assertThat(contract.getPriceReconcileReason()).isNull();
    }

    @Test
    void endedPendingAndHandoverContractsDoNotAcquireNewHold() {
        for (var status : List.of(ContractStatus.CANCELLED, ContractStatus.EXPIRED,
                ContractStatus.PENDING, ContractStatus.PENDING_HANDOVER)) {
            contract.setStatus(status);
            assertThat(classify(observation("price_wrong", "3000"))).isEqualTo(Outcome.INDETERMINATE);
        }
    }

    @Test
    void versionReferenceOrOperationChangeRejectsStaleObservation() {
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        var plan = writer.begin(contract.getId(), 3L);
        contract.setPspSubscriptionRef("sub_replaced");
        assertThatThrownBy(() -> writer.complete(plan, observation("price_old", "3000")))
                .isInstanceOf(BusinessException.class);
        contract.setPspSubscriptionRef("sub_own");
        contract.setVersion(4L);
        assertThatThrownBy(() -> writer.complete(plan, observation("price_old", "3000")))
                .isInstanceOf(BusinessException.class);
        contract.setVersion(3L);
        when(operations.findFirstByContractIdOrderByIdDesc(contract.getId())).thenReturn(Optional.of(
                BillingContractOperationEntity.builder().id(UUID.randomUUID()).version(0L)
                        .status(BillingOperationStatus.FAILED).build()));
        assertThatThrownBy(() -> writer.complete(plan, observation("price_old", "3000")))
                .isInstanceOf(BusinessException.class);
        verify(reconcileRepository, never()).complete(any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void confirmedMatchConsumesTheObservedDurableRequest() {
        contract.setPriceReconcileRequestedAt(now.minusSeconds(10));
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        writer.complete(writer.begin(contract.getId(), 3L), observation("price_old", "3000"));
        assertThat(contract.getPriceReconcileRequestedAt()).isNull();
    }

    @Test
    void newerRequestRejectsAnOlderObservationWithoutConsumingMarker() {
        contract.setPriceReconcileRequestedAt(now.minusSeconds(10));
        var plan = writer.begin(contract.getId(), 3L);
        contract.setPriceReconcileRequestedAt(now.minusSeconds(9));
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        assertThatThrownBy(() -> writer.complete(plan, observation("price_old", "3000")))
                .isInstanceOf(BusinessException.class);
        assertThat(contract.getPriceReconcileRequestedAt()).isEqualTo(now.minusSeconds(9));
        verify(reconcileRepository, never()).complete(any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void expectedScopeMismatchIsNotFoundBeforeCheckingVersion() {
        assertThat(writer.begin(contract.getId(), 3L, EntitlementScopeKind.TEAM, 5L).snapshot().scopeKind())
                .isEqualTo(EntitlementScopeKind.TEAM);
        assertThatThrownBy(() -> writer.begin(contract.getId(), 999L, EntitlementScopeKind.ORG, 5L))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND));
    }

    @Test
    void completedOperationCannotHideBehindAnUnchangedMaximumUuid() {
        var maximum = BillingContractOperationEntity.builder().id(UUID.randomUUID()).version(0L)
                .status(BillingOperationStatus.FAILED).build();
        when(operations.findFirstByContractIdOrderByIdDesc(contract.getId())).thenReturn(Optional.of(maximum));
        when(operations.countByContractId(contract.getId())).thenReturn(1L);
        var before = writer.begin(contract.getId(), 3L);
        // UUIDv7は同ms内では乱数順なので、追加履歴がMAX UUIDを変えないことがある。
        when(operations.countByContractId(contract.getId())).thenReturn(2L);
        when(contracts.findByIdForPriceReconcileNowait(contract.getId())).thenReturn(Optional.of(contract));
        assertThatThrownBy(() -> writer.complete(before, observation("price_old", "3000")))
                .isInstanceOf(BusinessException.class);
        verify(reconcileRepository, never()).complete(any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    private Outcome classify(BillingPriceObservationGateway.Observation observation) {
        return BillingContractPriceReconcileStateWriter.classify(writer.begin(contract.getId(), 3L).snapshot(), observation);
    }

    private BillingPriceObservationGateway.Observation observation(String price, String amount) {
        return observation(List.of(item(price, amount)), true, BillingPriceObservationGateway.PendingChange.NO);
    }

    private BillingPriceObservationGateway.Observation observation(List<BillingPriceObservationGateway.Item> items,
            boolean complete, BillingPriceObservationGateway.PendingChange pending) {
        return new BillingPriceObservationGateway.Observation("sub_own", "cus_own", items, complete, pending);
    }

    private BillingPriceObservationGateway.Item item(String price, String amount) {
        return new BillingPriceObservationGateway.Item(price, new BigDecimal(amount), "jpy");
    }
}
