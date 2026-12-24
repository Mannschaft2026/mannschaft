package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetRecordDeferralEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublishedDeferralExecutionService.ClaimedDeferral;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRecordDeferralService.ReplayOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 公開回収の引き渡しと、非公開の遅延回収で残る r13 の取消・監査を確かめる。 */
@ExtendWith(MockitoExtension.class)
class ShiftBudgetRecordDeferralServiceR13Test {
    private static final long SHIFT_ID = 500;
    private static final long TEAM_ID = 77;
    private static final long ORGANIZATION_ID = 10;
    private static final long GENERATION = 3;
    private static final UUID DEFERRAL_ID = UUID.randomUUID();
    private static final byte[] DEFERRAL_BYTES = UuidBytes.toBytes(DEFERRAL_ID);
    private static final String OWNER = "owner-1";
    private static final Instant CREATED_AT = Instant.parse("2026-11-01T00:00:00Z");
    private static final ClaimedDeferral CLAIMED = new ClaimedDeferral(DEFERRAL_ID, SHIFT_ID, CREATED_AT);
    private static final ShiftBudgetConsumptionService.CancelOutcome CANCELLED =
            new ShiftBudgetConsumptionService.CancelOutcome(2, 0, 0, Map.of(ORGANIZATION_ID, 2L),
                    Map.of(1L, ORGANIZATION_ID), Map.of(ORGANIZATION_ID, Map.of(
                            com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason.SHIFT_UNPUBLISHED, 2L)));

    @Mock private ShiftBudgetRecordDeferralRepository deferralRepository;
    @Mock private ShiftBudgetRateQueryRepository rateQueryRepository;
    @Mock private ShiftBudgetConsumptionService consumptionService;
    @Mock private ShiftBudgetLockStepHooks hooks;
    @Mock private ShiftBudgetPublishedDeferralExecutionService publishedReplay;
    @Mock private ShiftBudgetFailedEventService failedEventService;
    @Mock private ShiftBudgetMonthlyCloseEventRepository eventRepository;
    @Mock private ShiftBudgetAllocationRepository allocationRepository;
    @Mock private ShiftBudgetCancellationAuditService cancellationAuditService;
    @InjectMocks private ShiftBudgetRecordDeferralService service;

    @BeforeEach
    void setUp() {
        var deferral = ShiftBudgetRecordDeferralEntity.builder()
                .shiftId(SHIFT_ID).closeEventId(UUID.randomUUID()).createdAt(CREATED_AT).build();
        when(deferralRepository.claim(DEFERRAL_BYTES, OWNER)).thenReturn(1);
        when(deferralRepository.extend(DEFERRAL_BYTES, OWNER)).thenReturn(1);
        when(deferralRepository.findById(DEFERRAL_ID)).thenReturn(Optional.of(deferral));
    }

    @Test
    void publishedDeferralReturnsTheAtomicallyAcknowledgedResult() {
        basics("PUBLISHED");
        when(publishedReplay.replayClaimed(CLAIMED, OWNER)).thenReturn(ReplayOutcome.REDEFERRED);
        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ReplayOutcome.REDEFERRED);
        verifyNoInteractions(consumptionService, cancellationAuditService);
        verify(deferralRepository, never()).resolve(any(), any(), any());
    }

    @Test
    void archivedBindingIsSettledBeforeTheOriginalCancellationAndAudit() {
        archived();
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION)).thenReturn(CANCELLED);
        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ReplayOutcome.REPLAYED);

        var order = inOrder(publishedReplay, consumptionService, cancellationAuditService, deferralRepository);
        order.verify(publishedReplay).settleNonPublishedBinding(CLAIMED, OWNER, TEAM_ID);
        order.verify(consumptionService).cancelForShift(SHIFT_ID, GENERATION);
        order.verify(cancellationAuditService).recordCancelled(eq(SHIFT_ID), eq(TEAM_ID), isNull(), eq(CANCELLED),
                eq(ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY));
        order.verify(deferralRepository).resolve(DEFERRAL_BYTES, OWNER, "REPLAYED");
    }

    @Test
    void archivedReplayDiscardsIfBindingSettlementLostItsLease() {
        basics("ARCHIVED");
        when(publishedReplay.settleNonPublishedBinding(CLAIMED, OWNER, TEAM_ID)).thenReturn(false);
        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ReplayOutcome.DISCARDED);
        verifyNoInteractions(consumptionService, cancellationAuditService);
        verify(deferralRepository, never()).resolve(any(), any(), any());
    }

    @Test
    void cancellationWithNoRowsDoesNotCreateAnAudit() {
        archived();
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION))
                .thenReturn(ShiftBudgetConsumptionService.CancelOutcome.none());

        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ReplayOutcome.REPLAYED);
        verifyNoInteractions(cancellationAuditService);
    }

    @Test
    void archivedAuditFailureDoesNotChangeTheReplayResult() {
        archived();
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION)).thenReturn(CANCELLED);
        doThrow(new IllegalStateException("監査 enqueue 拒否を模す")).when(cancellationAuditService)
                .recordCancelled(any(), any(), any(), any(), any());

        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ReplayOutcome.REPLAYED);
        verify(deferralRepository).resolve(DEFERRAL_BYTES, OWNER, "REPLAYED");
    }

    private void archived() {
        basics("ARCHIVED");
        when(publishedReplay.settleNonPublishedBinding(CLAIMED, OWNER, TEAM_ID)).thenReturn(true);
        when(deferralRepository.resolve(DEFERRAL_BYTES, OWNER, "REPLAYED")).thenReturn(1);
    }

    private void basics(String status) {
        when(rateQueryRepository.findScheduleBasics(SHIFT_ID))
                .thenReturn(List.<Object[]>of(new Object[] {TEAM_ID, status, Boolean.FALSE, GENERATION}));
    }
}
