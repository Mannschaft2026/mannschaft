package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingPayerHandoverSlotReservationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-20T15:00:00Z"), ZoneOffset.UTC);

    @Mock private ActiveContractPointerRepository pointers;

    private final BillingContractEntity old = contract(ContractStatus.ACTIVE);
    private final BillingContractEntity successor = contract(ContractStatus.PENDING_HANDOVER);

    @Test
    void reservationGivesExistingSlotToSuccessorWithoutExpiringOldContract() {
        var pointer = pointerOwnedBy(old.getId());
        var reservation = new BillingPayerHandoverSlotReservation(pointers, CLOCK);

        reservation.reserve(old, successor);
        reservation.reserve(old, successor);

        assertThat(pointer.getContractId()).isEqualTo(successor.getId());
        assertThat(old.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(successor.getStatus()).isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    @Test
    void unrelatedOwnerIsNeverReplaced() {
        UUID unrelated = UUID.randomUUID();
        var pointer = pointerOwnedBy(unrelated);

        assertThatThrownBy(() -> new BillingPayerHandoverSlotReservation(pointers, CLOCK).reserve(old, successor))
                .isInstanceOf(BusinessException.class);
        assertThat(pointer.getContractId()).isEqualTo(unrelated);
    }

    @Test
    void cannotTakeAnUnreservedSlotAfterOldPeriodEnd() {
        var pointer = pointerOwnedBy(old.getId());
        old.setCurrentPeriodEnd(LocalDateTime.now(CLOCK));

        assertThatThrownBy(() -> new BillingPayerHandoverSlotReservation(pointers, CLOCK).reserve(old, successor))
                .isInstanceOf(BusinessException.class);
        assertThat(pointer.getContractId()).isEqualTo(old.getId());
    }

    @Test
    void recoversTheSlotAfterTheVerifiedEndAndAnEarlierDeletionWebhook() {
        old.setStatus(ContractStatus.EXPIRED);
        old.setCurrentPeriodEnd(LocalDateTime.now(CLOCK));
        when(pointers.findBySlotForUpdate(EntitlementScopeKind.TEAM, 7L, ContractKind.PLAN, ""))
                .thenReturn(Optional.empty());

        new BillingPayerHandoverSlotReservation(pointers, CLOCK).recoverAfterVerifiedEnd(old, successor);

        org.mockito.Mockito.verify(pointers).saveAndFlush(org.mockito.ArgumentMatchers.argThat(pointer ->
                successor.getId().equals(pointer.getContractId()) && pointer.getScopeId().equals(7L)));
    }

    @Test
    void aVerifiedEndCannotReplaceAnotherContractThatHasAcquiredTheSlot() {
        old.setStatus(ContractStatus.EXPIRED);
        old.setCurrentPeriodEnd(LocalDateTime.now(CLOCK));
        var unrelated = UUID.randomUUID();
        var pointer = pointerOwnedBy(unrelated);

        assertThatThrownBy(() -> new BillingPayerHandoverSlotReservation(pointers, CLOCK)
                .recoverAfterVerifiedEnd(old, successor)).isInstanceOf(BusinessException.class);
        assertThat(pointer.getContractId()).isEqualTo(unrelated);
    }

    private ActiveContractPointerEntity pointerOwnedBy(UUID contractId) {
        var pointer = ActiveContractPointerEntity.builder().contractId(contractId).build();
        when(pointers.findBySlotForUpdate(EntitlementScopeKind.TEAM, 7L, ContractKind.PLAN, ""))
                .thenReturn(Optional.of(pointer));
        return pointer;
    }

    private BillingContractEntity contract(ContractStatus status) {
        return BillingContractEntity.builder()
                .id(UUID.randomUUID())
                .scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(7L)
                .contractKind(ContractKind.PLAN)
                .planKey("PAID")
                .status(status)
                .currentPeriodEnd(LocalDateTime.now(CLOCK).plusDays(2))
                .build();
    }
}
