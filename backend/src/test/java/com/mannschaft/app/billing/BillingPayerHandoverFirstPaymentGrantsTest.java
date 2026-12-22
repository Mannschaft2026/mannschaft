package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingPayerHandoverFirstPaymentGrantsTest {

    private static final Instant PERIOD_END = Instant.parse("2026-12-31T15:00:00Z");
    private static final LocalDateTime GRACE_START = LocalDateTime.ofInstant(PERIOD_END, ZoneOffset.UTC);
    private static final LocalDateTime GRACE_END = GRACE_START.plusDays(7);

    @Mock private EntitlementRepository entitlements;

    private final UUID oldId = UUID.randomUUID();
    private final UUID newId = UUID.randomUUID();
    private final BillingContractEntity oldContract = contract(oldId, ContractStatus.EXPIRED);
    private final BillingContractEntity newContract = contract(newId, ContractStatus.PENDING_HANDOVER);

    @Test
    void oldContractAlreadyExpired_exactGraceAndNoPaidGrant() {
        when(entitlements.findFeatureKeysEffectiveImmediatelyBefore(
                EntitlementSourceKind.PLAN, oldId, GRACE_START)).thenReturn(List.of("paid.feature"));

        var service = serviceAt(PERIOD_END.plusSeconds(1800));
        assertThat(service.grantOnDecline(oldContract, newContract, PERIOD_END)).containsExactly("paid.feature");

        var grant = savedGrant();
        assertThat(grant.getSourceRefId()).isEqualTo(newId);
        assertThat(grant.getValidFrom()).isEqualTo(GRACE_START);
        assertThat(grant.getValidUntil()).isEqualTo(GRACE_END);
        assertThat(grant.isActiveAt(GRACE_START.minusNanos(1000))).isFalse();
        assertThat(grant.isActiveAt(GRACE_START)).isTrue();
        assertThat(grant.isActiveAt(GRACE_END.minusNanos(1000))).isTrue();
        assertThat(grant.isActiveAt(GRACE_END)).isFalse();
        assertThat(oldContract.getStatus()).isEqualTo(ContractStatus.EXPIRED);
        assertThat(newContract.getStatus()).isEqualTo(ContractStatus.PENDING_HANDOVER);
    }

    @Test
    void declineBeforePeriodEnd_doesNotIssue() {
        assertThat(serviceAt(PERIOD_END.minusMillis(1))
                .grantOnDecline(oldContract, newContract, PERIOD_END)).isEmpty();
        verifyNoInteractions(entitlements);
    }

    @Test
    void preparedGrantStartsAtPeriodEndEvenIfRecordedEarlier() {
        oldContract.setStatus(ContractStatus.ACTIVE);
        when(entitlements.findFeatureKeysEffectiveImmediatelyBefore(
                EntitlementSourceKind.PLAN, oldId, GRACE_START)).thenReturn(List.of("paid.feature"));

        serviceAt(PERIOD_END.minusSeconds(3600)).prepareGrace(oldContract, newContract, PERIOD_END);

        var grant = savedGrant();
        assertThat(grant.isActiveAt(GRACE_START.minusSeconds(1))).isFalse();
        assertThat(grant.isActiveAt(GRACE_START)).isTrue();
        assertThat(grant.isActiveAt(GRACE_END)).isFalse();
        assertThat(oldContract.getStatus()).isEqualTo(ContractStatus.ACTIVE);
    }

    @Test
    void lateDeclineCannotStartNewGraceWindow() {
        assertThat(serviceAt(PERIOD_END.plusSeconds(7 * 86400))
                .grantOnDecline(oldContract, newContract, PERIOD_END)).isEmpty();
        verifyNoInteractions(entitlements);
    }

    @Test
    void duplicateDeclineDoesNotExtendOrReissueGrant() {
        when(entitlements.findFeatureKeysEffectiveImmediatelyBefore(
                EntitlementSourceKind.PLAN, oldId, GRACE_START)).thenReturn(List.of("paid.feature"));
        when(entitlements.findFeatureKeysIssuedAt(EntitlementSourceKind.PLAN, newId, GRACE_START))
                .thenReturn(List.of("paid.feature"));

        assertThat(serviceAt(PERIOD_END.plusSeconds(2 * 86400))
                .grantOnDecline(oldContract, newContract, PERIOD_END)).isEmpty();
    }

    @Test
    void laterConfirmedPaymentGetsRegularGrantWhileGraceRemainsBounded() {
        when(entitlements.findFeatureKeysEffectiveImmediatelyBefore(
                EntitlementSourceKind.PLAN, oldId, GRACE_START)).thenReturn(List.of("paid.feature"));

        Instant later = PERIOD_END.plusSeconds(7200);
        var service = serviceAt(later);
        assertThat(service.grantOnSettlement(oldContract, newContract, PERIOD_END, later, later))
                .containsExactly("paid.feature");

        var paidGrant = savedGrant();
        assertThat(paidGrant.getSourceRefId()).isEqualTo(newId);
        assertThat(paidGrant.getValidFrom()).isEqualTo(LocalDateTime.ofInstant(later, ZoneOffset.UTC));
        assertThat(paidGrant.getValidUntil()).isNull();
        assertThat(paidGrant.isActiveAt(GRACE_END)).isTrue();
    }

    @Test
    void firstSubmissionAtGraceExpiryCannotContinueHandover() {
        Instant cutoff = GRACE_END.toInstant(ZoneOffset.UTC);
        assertThatThrownBy(() -> serviceAt(cutoff)
                .grantOnSettlement(oldContract, newContract, PERIOD_END, cutoff, cutoff))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(entitlements);
    }

    @Test
    void reconcilesConfirmedPaymentAfterGraceOnlyForTheSubmissionMadeBeforeTheDeadline() {
        when(entitlements.findFeatureKeysEffectiveImmediatelyBefore(
                EntitlementSourceKind.PLAN, oldId, GRACE_START)).thenReturn(List.of("paid.feature"));
        Instant cutoff = GRACE_END.toInstant(ZoneOffset.UTC);
        Instant submitted = cutoff.minusMillis(500);
        Instant paid = cutoff.plusSeconds(2);

        assertThat(serviceAt(paid).grantOnSettlement(oldContract, newContract, PERIOD_END, submitted, paid))
                .containsExactly("paid.feature");
        assertThat(savedGrant().getValidFrom()).isEqualTo(LocalDateTime.ofInstant(paid, ZoneOffset.UTC));
    }

    @Test
    void termsCannotGrantRightsForADifferentScopeOrBoundary() {
        var service = serviceAt(PERIOD_END.plusSeconds(1800));
        assertThatThrownBy(() -> service.grantOnDecline(oldContract, newContract, PERIOD_END.minusSeconds(1)))
                .isInstanceOf(BusinessException.class);

        newContract.setScopeId(999L);
        assertThatThrownBy(() -> service.grantOnDecline(oldContract, newContract, PERIOD_END))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(entitlements);
    }

    private BillingPayerHandoverFirstPaymentGrants serviceAt(Instant now) {
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        return new BillingPayerHandoverFirstPaymentGrants(
                entitlements, new EntitlementIssuanceService(entitlements, clock), clock);
    }

    private EntitlementEntity savedGrant() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EntitlementEntity>> capture = ArgumentCaptor.forClass(List.class);
        verify(entitlements).saveAll(capture.capture());
        assertThat(capture.getValue()).hasSize(1);
        return capture.getValue().getFirst();
    }

    private BillingContractEntity contract(UUID id, ContractStatus status) {
        return BillingContractEntity.builder()
                .id(id)
                .scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(7L)
                .contractKind(ContractKind.PLAN)
                .planKey("PAID")
                .status(status)
                .currentPeriodEnd(GRACE_START)
                .build();
    }
}
