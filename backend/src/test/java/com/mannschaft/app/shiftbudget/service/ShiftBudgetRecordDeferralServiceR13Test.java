package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetRecordDeferralEntity;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionRecordListener;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-260909-2152 Codex 検分 r13 の遅延回収（{@link ShiftBudgetRecordDeferralService#replay}）への指摘。
 *
 * <ul>
 *   <li>P1: 公開中のシフトの回収で行う整合取消（cancel）にも、再公開の掃除と同じ組織別の機能フラグ絞り込みを適用する。
 *       機能 OFF 組織の旧世代 PLANNED を取り消して残高を減らさない（後続の公開リスナーも OFF 組織には再計上しない）。</li>
 *   <li>P2: 回収で実際に取り消した組織と件数を、通常の取消と同じ監査処理（{@link ShiftBudgetCancellationAuditService}）に通す。
 *       最初の取消リスナーは取消0件（遅延）で監査を残さないため、回収側で記録しないと監査が欠落する。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-260909-2152 r13 遅延回収: 機能フラグの組織別絞り込みと取消監査")
class ShiftBudgetRecordDeferralServiceR13Test {

    private static final Long SHIFT_ID = 500L;
    private static final Long TEAM_ID = 77L;
    private static final Long ORG_ON = 10L;
    private static final Long ORG_OFF = 20L;
    private static final long GENERATION = 3L;
    private static final UUID DEFERRAL_ID = UUID.randomUUID();
    private static final String OWNER = "owner-1";

    @Mock private ShiftBudgetRecordDeferralRepository deferralRepository;
    @Mock private ShiftBudgetRateQueryRepository rateQueryRepository;
    @Mock private ShiftBudgetConsumptionService consumptionService;
    @Mock private ShiftBudgetLockStepHooks hooks;
    @Mock private ObjectProvider<ShiftBudgetConsumptionRecordListener> recordListenerProvider;
    @Mock private ShiftBudgetConsumptionRecordListener recordListener;
    @Mock private ShiftBudgetFailedEventService failedEventService;
    @Mock private ShiftBudgetMonthlyCloseEventRepository eventRepository;
    @Mock private ShiftBudgetAllocationRepository allocationRepository;
    @Mock private ShiftBudgetConsumptionRepository consumptionRepository;
    @Mock private ShiftBudgetFeatureService featureService;
    @Mock private ShiftBudgetCancellationAuditService cancellationAuditService;

    private ShiftBudgetRecordDeferralService service;

    @BeforeEach
    void setUp() {
        service = new ShiftBudgetRecordDeferralService(deferralRepository, rateQueryRepository, consumptionService, hooks,
                recordListenerProvider, failedEventService, eventRepository, allocationRepository, consumptionRepository,
                featureService, cancellationAuditService, Clock.fixed(Instant.parse("2026-11-01T00:00:00Z"), ZoneId.of("Asia/Tokyo")));
        ShiftBudgetRecordDeferralEntity deferral = ShiftBudgetRecordDeferralEntity.builder()
                .shiftId(SHIFT_ID).closeEventId(UUID.randomUUID()).build();
        lenient().when(deferralRepository.claim(any(), eq(OWNER))).thenReturn(1);
        lenient().when(deferralRepository.extend(any(), eq(OWNER))).thenReturn(1);
        lenient().when(deferralRepository.resolve(any(), eq(OWNER), anyString())).thenReturn(1);
        lenient().when(deferralRepository.findById(DEFERRAL_ID)).thenReturn(Optional.of(deferral));
        lenient().when(recordListenerProvider.getObject()).thenReturn(recordListener);
        lenient().when(recordListener.onShiftPublished(any(ShiftPublishedEvent.class))).thenReturn(ShiftRecordOutcome.empty());
        List<ShiftBudgetConsumptionRepository.PlannedAllocationRow> rows = List.of(row(1L, ORG_ON), row(2L, ORG_OFF));
        lenient().when(consumptionRepository.findLiveAllocationRowsByShiftId(SHIFT_ID)).thenReturn(rows);
        lenient().when(featureService.isEnabled(ORG_ON)).thenReturn(true);
        lenient().when(featureService.isEnabled(ORG_OFF)).thenReturn(false);
    }

    @Test
    @DisplayName("P1 公開中の回収の整合取消は機能有効組織だけに絞り、機能 OFF 組織の旧世代 PLANNED は取り消さない")
    void 公開中の回収は機能有効組織だけ取り消す() {
        basics("PUBLISHED");
        when(consumptionService.cancelForShiftInOrganizations(SHIFT_ID, GENERATION, Set.of(ORG_ON)))
                .thenReturn(ShiftBudgetConsumptionService.CancelOutcome.none());

        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ShiftBudgetRecordDeferralService.ReplayOutcome.REPLAYED);

        verify(consumptionService).cancelForShiftInOrganizations(SHIFT_ID, GENERATION, Set.of(ORG_ON));
        verify(consumptionService, never()).cancelForShift(anyLong(), anyLong());
    }

    @Test
    @DisplayName("P1 公開中のシフトの生存行がすべて機能 OFF 組織なら、整合取消を行わない")
    void 全組織OFFなら整合取消しない() {
        basics("PUBLISHED");
        List<ShiftBudgetConsumptionRepository.PlannedAllocationRow> offOnly = List.of(row(2L, ORG_OFF));
        when(consumptionRepository.findLiveAllocationRowsByShiftId(SHIFT_ID)).thenReturn(offOnly);

        service.replay(DEFERRAL_ID, OWNER);

        verify(consumptionService, never()).cancelForShiftInOrganizations(anyLong(), anyLong(), any());
        verify(consumptionService, never()).cancelForShift(anyLong(), anyLong());
    }

    @Test
    @DisplayName("P2 公開取消の回収で実際に取り消した組織・件数を、通常の取消と同じ監査処理に通す")
    void 非公開の回収の取消を監査する() {
        basics("ARCHIVED");
        ShiftBudgetConsumptionService.CancelOutcome outcome = new ShiftBudgetConsumptionService.CancelOutcome(2, 0, 0,
                Map.of(ORG_ON, 2L), Map.of(1L, ORG_ON));
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION)).thenReturn(outcome);

        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ShiftBudgetRecordDeferralService.ReplayOutcome.REPLAYED);

        verify(cancellationAuditService).recordCancelled(eq(SHIFT_ID), eq(TEAM_ID), isNull(), eq(outcome),
                eq(ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY));
    }

    @Test
    @DisplayName("P2 公開中の回収の整合取消で取り消した分も監査する")
    void 公開中の回収の取消を監査する() {
        basics("PUBLISHED");
        ShiftBudgetConsumptionService.CancelOutcome outcome = new ShiftBudgetConsumptionService.CancelOutcome(1, 0, 0,
                Map.of(ORG_ON, 1L), Map.of(1L, ORG_ON));
        when(consumptionService.cancelForShiftInOrganizations(SHIFT_ID, GENERATION, Set.of(ORG_ON))).thenReturn(outcome);

        service.replay(DEFERRAL_ID, OWNER);

        verify(cancellationAuditService).recordCancelled(eq(SHIFT_ID), eq(TEAM_ID), isNull(), eq(outcome),
                eq(ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY));
    }

    @Test
    @DisplayName("P2 取消0件（すべて遅延・対象なし）なら監査しない")
    void 取消0件は監査しない() {
        basics("ARCHIVED");
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION))
                .thenReturn(ShiftBudgetConsumptionService.CancelOutcome.none());

        service.replay(DEFERRAL_ID, OWNER);

        verify(cancellationAuditService, never()).recordCancelled(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P2 監査の投入失敗は取消（コミット済み）の結果を変えず、回収は REPLAYED で確定する")
    void 監査の失敗で回収結果を変えない() {
        basics("ARCHIVED");
        ShiftBudgetConsumptionService.CancelOutcome outcome = new ShiftBudgetConsumptionService.CancelOutcome(1, 0, 0,
                Map.of(ORG_ON, 1L), Map.of(1L, ORG_ON));
        when(consumptionService.cancelForShift(SHIFT_ID, GENERATION)).thenReturn(outcome);
        doThrow(new IllegalStateException("監査 enqueue 拒否を模す")).when(cancellationAuditService)
                .recordCancelled(any(), any(), any(), any(), any());

        assertThat(service.replay(DEFERRAL_ID, OWNER)).isEqualTo(ShiftBudgetRecordDeferralService.ReplayOutcome.REPLAYED);
        verify(deferralRepository).resolve(any(), eq(OWNER), eq("REPLAYED"));
    }

    private void basics(String status) {
        List<Object[]> rows = List.<Object[]>of(new Object[] {TEAM_ID, status, Boolean.FALSE, GENERATION});
        when(rateQueryRepository.findScheduleBasics(SHIFT_ID)).thenReturn(rows);
    }

    private static ShiftBudgetConsumptionRepository.PlannedAllocationRow row(Long allocationId, Long organizationId) {
        ShiftBudgetConsumptionRepository.PlannedAllocationRow r = mock(ShiftBudgetConsumptionRepository.PlannedAllocationRow.class);
        lenient().when(r.getAllocationId()).thenReturn(allocationId);
        lenient().when(r.getOrganizationId()).thenReturn(organizationId);
        lenient().when(r.getPlannedCount()).thenReturn(1L);
        return r;
    }
}
