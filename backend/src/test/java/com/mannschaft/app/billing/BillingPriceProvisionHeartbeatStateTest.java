package com.mannschaft.app.billing;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.billing.api.PriceRevisionProvisionStateWriter;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** heartbeat・世代claim・旧workerの停止をDB状態遷移単位で固定する。 */
@ExtendWith(MockitoExtension.class)
class BillingPriceProvisionHeartbeatStateTest {
    private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");
    private static final Instant CUTOFF = NOW.minusSeconds(540);
    @Mock private BillingPriceVersionRepository versions;
    @Mock private BillingPriceBandVersionRepository bands;
    @Mock private AuditLogService audit;
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private BillingPriceVersionEntity revision;
    private BillingPriceBandVersionEntity band;

    @BeforeEach
    void setUp() {
        revision = BillingPriceVersionEntity.builder().id(UUID.randomUUID()).lockVersion(5L)
                .productKind(BillingProductKind.PLAN).productKey("FULL").scopeKind(EntitlementScopeKind.TEAM)
                .status(BillingPriceVersionStatus.PROVISIONING).build();
        band = BillingPriceBandVersionEntity.builder().id(UUID.randomUUID()).priceVersionId(revision.getId())
                .productKind(BillingProductKind.PLAN).productKey("FULL")
                .status(BillingPriceVersionStatus.PROVISIONING).updatedAt(CUTOFF.minusSeconds(1))
                .inputAmount(1000L).taxBehavior(BillingTaxBehavior.EXCLUSIVE).build();
    }

    @Test
    void renewReportsLostGenerationWithoutChangingVersion() {
        var heartbeats = new BillingPriceProvisionHeartbeatService(versions, clock);
        when(versions.renewProvisionHeartbeat(revision.getId(), 5L, NOW)).thenReturn(1);
        assertThat(heartbeats.renew(revision.getId(), 5L)).isTrue();
        assertThat(heartbeats.renew(revision.getId(), 4L)).isFalse();
        verify(versions, never()).save(any());
    }

    @Test
    void disabledHeartbeatDoesNotWriteAndManualReconcileKeepsExistingGeneration() {
        stubLockedRevisionAndBands();
        var heartbeats = new BillingPriceProvisionHeartbeatService(versions, clock, false);
        assertThat(heartbeats.renew(revision.getId(), 5L)).isTrue();
        verify(versions, never()).renewProvisionHeartbeat(any(), org.mockito.ArgumentMatchers.anyLong(), any());
        var legacy = new BillingPriceReconcileStateWriter(versions, bands, audit, clock, false);
        assertThat(legacy.begin(revision.getId(), 5L, CUTOFF).lockVersion()).isEqualTo(5L);
        assertThat(revision.getProvisionHeartbeatAt()).isNull();
        verify(versions, never()).save(any());
    }

    @Test
    void freshHeartbeatAndExactBoundaryCannotBeClaimedEvenIfBandsAreOld() {
        stubLockedRevisionAndBands();
        for (Instant heartbeat : List.of(NOW, CUTOFF)) {
            revision.setProvisionHeartbeatAt(heartbeat);
            assertInProgress(() -> reconcile().begin(revision.getId(), 5L, CUTOFF));
        }
        verify(versions, never()).save(any());
    }

    @Test
    void oldHeartbeatControlsStalenessEvenIfBandWasRecentlyUpdated() {
        stubLockedRevisionAndBands();
        revision.setProvisionHeartbeatAt(CUTOFF.minusNanos(1000));
        band.setUpdatedAt(NOW);
        advanceVersionOnFlush();
        var plan = reconcile().begin(revision.getId(), 5L, CUTOFF);
        assertThat(plan.lockVersion()).isEqualTo(6L);
        assertThat(revision.getProvisionHeartbeatAt()).isEqualTo(NOW);
        var order = inOrder(versions, bands);
        order.verify(versions).findByIdForProvisionUpdate(revision.getId());
        order.verify(bands).findAllByPriceVersionIdForUpdate(revision.getId());
    }

    @Test
    void legacyNullHeartbeatRequiresEveryProvisioningBandStrictlyOlderThanCutoff() {
        stubLockedRevisionAndBands();
        band.setUpdatedAt(null);
        assertInProgress(() -> reconcile().begin(revision.getId(), 5L, CUTOFF));
        band.setUpdatedAt(CUTOFF);
        assertInProgress(() -> reconcile().begin(revision.getId(), 5L, CUTOFF));
        band.setUpdatedAt(CUTOFF.minusNanos(1000));
        advanceVersionOnFlush();
        assertThat(reconcile().begin(revision.getId(), 5L, CUTOFF).lockVersion()).isEqualTo(6L);
    }

    @Test
    void oneFreshLegacyBandPreventsClaimingAllOtherOldBands() {
        stubLockedRevisionAndBands();
        var fresh = band.toBuilder().id(UUID.randomUUID()).updatedAt(CUTOFF).build();
        when(bands.findAllByPriceVersionIdForUpdate(revision.getId())).thenReturn(List.of(band, fresh));
        assertInProgress(() -> reconcile().begin(revision.getId(), 5L, CUTOFF));
        verify(versions, never()).save(any());
    }

    @Test
    void claimedGenerationRejectsSecondClaimAndOldProvisionOrReconcileCompletion() {
        stubLockedRevisionAndBands();
        advanceVersionOnFlush();
        reconcile().begin(revision.getId(), 5L, CUTOFF);
        assertLockConflict(() -> reconcile().begin(revision.getId(), 5L, CUTOFF));
        assertLockConflict(() -> reconcile().complete(revision.getId(), 5L, List.of(), null));
        var provision = new PriceRevisionProvisionStateWriter(versions, bands, audit, clock);
        assertLockConflict(() -> provision.complete(revision.getId(), 5L, List.of(), null,
                AuditEventType.PRICE_REVISION_PROVISIONED));
        verify(bands, never()).saveAll(any());
    }

    @Test
    void provisionAndRetryBeginResetHeartbeatAndReturnNewGeneration() {
        stubLockedRevisionAndBands();
        advanceVersionOnFlush();
        revision.setStatus(BillingPriceVersionStatus.PROVISION_FAILED);
        revision.setProvisionHeartbeatAt(CUTOFF.minusSeconds(1));
        band.setStatus(BillingPriceVersionStatus.PROVISION_FAILED);
        var provision = new PriceRevisionProvisionStateWriter(versions, bands, audit, clock);
        var plan = provision.begin(revision.getId(), 5L, BillingPriceVersionStatus.PROVISION_FAILED,
                Set.of(BillingPriceVersionStatus.PROVISION_FAILED));
        assertThat(plan.lockVersion()).isEqualTo(6L);
        assertThat(revision.getProvisionHeartbeatAt()).isEqualTo(NOW);
        assertThat(revision.getStatus()).isEqualTo(BillingPriceVersionStatus.PROVISIONING);
    }

    private BillingPriceReconcileStateWriter reconcile() {
        return new BillingPriceReconcileStateWriter(versions, bands, audit, clock);
    }

    private void stubLockedRevisionAndBands() {
        org.mockito.Mockito.lenient().when(versions.findByIdForProvisionUpdate(revision.getId()))
                .thenReturn(Optional.of(revision));
        org.mockito.Mockito.lenient().when(versions.findByIdAndDeletedAtIsNull(revision.getId()))
                .thenReturn(Optional.of(revision));
        org.mockito.Mockito.lenient().when(bands.findAllByPriceVersionIdForUpdate(revision.getId()))
                .thenReturn(List.of(band));
    }

    private void advanceVersionOnFlush() {
        org.mockito.Mockito.lenient().doAnswer(invocation -> {
            revision.setLockVersion(revision.getLockVersion() + 1);
            return null;
        }).when(versions).flush();
    }

    private void assertInProgress(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(PriceRevisionErrorCode.PROVISION_IN_PROGRESS);
    }

    private void assertLockConflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(PriceRevisionErrorCode.LOCK_VERSION_CONFLICT);
    }
}
