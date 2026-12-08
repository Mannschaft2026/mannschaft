package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.budget.dto.ShiftBudgetMonthlyPostResult;
import com.mannschaft.app.budget.service.ShiftBudgetMonthlyJournalService;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-260909-2152 Codex 検分 r13 の段取り役への指摘。
 *
 * <ul>
 *   <li>P2（障害隔離）: 日次締めの組織別機能フラグの取得も組織単位の try の内側で行う。取得が例外でも、その組織の失敗イベント
 *       （CLOSE_FAILED）を残し、後続の組織の締めを続ける。</li>
 *   <li>P2（結果件数）: {@code commit()} の戻り値で実際に状態を遷移させたものと既に締め済みだったもの（並行実行が先に確定）を区別し、
 *       件数・消化件数・バッチ監査には遷移させた分だけを数える。既締めは already に数える。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-260909-2152 r13 段取り役: 機能フラグ取得の障害隔離と commit 結果による件数")
class MonthlyShiftBudgetCloseCoordinatorR13Test {

    private static final Long ORG_A = 10L;
    private static final Long ORG_B = 20L;
    private static final YearMonth OCT = YearMonth.of(2026, 10);
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 19);
    private static final ShiftBudgetClosePeriodResolver.ResolvedPeriod OCT_PERIOD =
            new ShiftBudgetClosePeriodResolver.ResolvedPeriod(OCT, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), 0, true);

    @Mock private ShiftBudgetAllocationRepository allocationRepository;
    @Mock private ShiftBudgetMonthlyCloseEventRepository eventRepository;
    @Mock private ShiftBudgetRecordDeferralRepository deferralRepository;
    @Mock private ShiftBudgetFailedEventRepository failedEventRepository;
    @Mock private ShiftBudgetClosePeriodResolver periodResolver;
    @Mock private ShiftBudgetCloseStageService stage;
    @Mock private ShiftBudgetMonthlyJournalService journalService;
    @Mock private ShiftBudgetRecordDeferralService deferralService;
    @Mock private ShiftBudgetFailedEventService failedEventService;
    @Mock private ShiftBudgetFeatureService featureService;
    @Mock private ShiftBudgetBusinessDateProvider dateProvider;
    @Mock private ShiftBudgetLockStepHooks hooks;
    @Mock private AuditLogService auditLogService;

    @InjectMocks
    private MonthlyShiftBudgetCloseCoordinator coordinator;

    private ShiftBudgetAllocationEntity allocationA;
    private ShiftBudgetAllocationEntity allocationB;

    @BeforeEach
    void setUp() {
        allocationA = allocation(1L, ORG_A);
        allocationB = allocation(2L, ORG_B);
        lenient().when(dateProvider.today()).thenReturn(TODAY);
        for (Long org : List.of(ORG_A, ORG_B)) {
            lenient().when(periodResolver.closingDayFunction(org)).thenReturn(k -> 0);
            lenient().when(periodResolver.resolve(org, OCT)).thenReturn(OCT_PERIOD);
            lenient().when(periodResolver.ensureFixed(eq(org), eq(OCT), any(), any())).thenReturn(OCT_PERIOD);
        }
        lenient().when(allocationRepository.findLiveByOrgStartingOnOrBefore(ORG_A, OCT_PERIOD.end()))
                .thenReturn(List.of(allocationA));
        lenient().when(eventRepository.findDailyCandidateAllocationIds(TODAY.minusDays(1))).thenReturn(List.of(1L, 2L));
        lenient().when(allocationRepository.findAllById(List.of(1L, 2L))).thenReturn(List.of(allocationA, allocationB));
        lenient().when(journalService.post(any())).thenReturn(
                new ShiftBudgetMonthlyPostResult(ShiftBudgetMonthlyPostResult.Outcome.POSTED, 99L, null));
    }

    @Test
    @DisplayName("P2 機能フラグの取得が例外の組織は失敗イベント CLOSE_FAILED を残し、後続の組織の締めは続ける")
    void 機能フラグ取得の失敗を組織単位で隔離する() {
        when(featureService.isEnabled(ORG_A)).thenThrow(new IllegalStateException("フラグ取得の DB 障害を模す"));
        when(featureService.isEnabled(ORG_B)).thenReturn(true);
        when(stage.prepare(2L, OCT)).thenReturn(prepared());
        stubCommitTransitioned();

        MonthlyShiftBudgetCloseCoordinator.DailyCloseResult result = coordinator.closeAll(TODAY);

        verify(failedEventService).recordFailure(eq(ORG_A), eq(ShiftBudgetFailedEventType.MONTHLY_CLOSE), isNull(),
                argThat((Map<String, Object> p) -> "CLOSE_FAILED".equals(p.get("operation"))), anyString());
        verify(stage, never()).prepare(eq(1L), any());
        verify(stage).prepare(2L, OCT);
        assertThat(result.processedOrganizationIds()).containsExactly(ORG_B);
        assertThat(result.closedAllocations()).isEqualTo(1);
        assertThat(result.failedAllocations()).isEqualTo(1);
    }

    @Test
    @DisplayName("P2 手動締め: 並行実行が先に締めて commit が既締めを返した割当は closed に数えず already に数える（消化件数も数えない）")
    void 既締めのcommitは手動締めの成功に数えない() {
        when(stage.prepare(1L, OCT)).thenReturn(prepared());
        when(stage.commit(any(), any())).thenReturn(false);

        MonthlyShiftBudgetCloseCoordinator.CloseResult result = coordinator.close(ORG_A, OCT, new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)));

        assertThat(result.closedAllocations()).isZero();
        assertThat(result.alreadyClosedAllocations()).isEqualTo(1);
        assertThat(result.closedConsumptions()).isZero();
        assertThat(result.failedAllocations()).isZero();
    }

    @Test
    @DisplayName("P2 バッチ入口: commit が既締めを返した期間は締め件数に数えず、SHIFT_BUDGET_MONTHLY_CLOSED を記録しない")
    void 既締めのcommitはバッチ監査に数えない() {
        when(featureService.isEnabled(ORG_A)).thenReturn(true);
        when(stage.prepare(1L, OCT)).thenReturn(prepared());
        when(stage.commit(any(), any())).thenReturn(false);

        MonthlyShiftBudgetCloseCoordinator.CloseResult result = coordinator.closeFromBatch(ORG_A, OCT);

        assertThat(result.closedAllocations()).isZero();
        verify(auditLogService, never()).record(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P2 日次バッチ: commit が既締めを返した割当は closed に数えず、監査も記録しない")
    void 既締めのcommitは日次バッチの成功に数えない() {
        when(featureService.isEnabled(ORG_A)).thenReturn(true);
        when(featureService.isEnabled(ORG_B)).thenReturn(false);
        when(stage.prepare(1L, OCT)).thenReturn(prepared());
        when(stage.commit(any(), any())).thenReturn(false);

        MonthlyShiftBudgetCloseCoordinator.DailyCloseResult result = coordinator.closeAll(TODAY);

        assertThat(result.closedAllocations()).isZero();
        assertThat(result.failedAllocations()).isZero();
        verify(auditLogService, never()).record(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P2 commit が状態を遷移させた割当だけを closed・消化件数・監査に数える")
    void 遷移したcommitだけ数える() {
        when(featureService.isEnabled(ORG_A)).thenReturn(true);
        when(stage.prepare(1L, OCT)).thenReturn(prepared());
        stubCommitTransitioned();

        MonthlyShiftBudgetCloseCoordinator.CloseResult result = coordinator.closeFromBatch(ORG_A, OCT);

        assertThat(result.closedAllocations()).isEqualTo(1);
        assertThat(result.closedConsumptions()).isEqualTo(3);
        verify(auditLogService).record(eq("SHIFT_BUDGET_MONTHLY_CLOSED"), isNull(), isNull(), any(), eq(ORG_A), isNull(),
                isNull(), isNull(), anyString());
    }

    @Test
    @DisplayName("r14 P2 手動の追いつき締めで、指定期間より前の期間を並行実行が先に確定していても already に数えない（指定期間だけを割当単位で数える）")
    void 前の期間の既締めはalreadyに数えない() {
        YearMonth sep = YearMonth.of(2026, 9);
        ShiftBudgetClosePeriodResolver.ResolvedPeriod sepPeriod = new ShiftBudgetClosePeriodResolver.ResolvedPeriod(
                sep, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30), 0, true);
        ShiftBudgetAllocationEntity spanning = allocation(3L, ORG_A);
        when(spanning.getPeriodStart()).thenReturn(LocalDate.of(2026, 9, 1));
        when(allocationRepository.findLiveByOrgStartingOnOrBefore(ORG_A, OCT_PERIOD.end())).thenReturn(List.of(spanning));
        when(periodResolver.ensureFixed(eq(ORG_A), eq(sep), any(), any())).thenReturn(sepPeriod);
        when(stage.prepare(3L, sep)).thenReturn(prepared());
        when(stage.prepare(3L, OCT)).thenReturn(prepared());
        // 9月は並行実行が先に確定（既締め）、10月はこの実行が確定
        when(stage.commit(any(), any())).thenReturn(false, true);

        MonthlyShiftBudgetCloseCoordinator.CloseResult result = coordinator.close(ORG_A, OCT, new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)));

        assertThat(result.closedAllocations()).isEqualTo(1);
        assertThat(result.alreadyClosedAllocations()).as("指定期間（10月）は既締めでない").isZero();
    }

    // ───────────────────────── 補助 ─────────────────────────

    /** Commit は状態を遷移させた。 */
    private void stubCommitTransitioned() {
        when(stage.commit(any(), any())).thenReturn(true);
    }

    private static ShiftBudgetCloseStageService.PrepareResult prepared() {
        return new ShiftBudgetCloseStageService.PrepareResult(UUID.randomUUID(), 3, new BigDecimal("12000.00"),
                LocalDate.of(2026, 10, 31));
    }

    private static ShiftBudgetAllocationEntity allocation(Long id, Long org) {
        ShiftBudgetAllocationEntity a = mock(ShiftBudgetAllocationEntity.class);
        lenient().when(a.getId()).thenReturn(id);
        lenient().when(a.getOrganizationId()).thenReturn(org);
        lenient().when(a.getPeriodStart()).thenReturn(LocalDate.of(2026, 10, 1));
        lenient().when(a.getPeriodEnd()).thenReturn(LocalDate.of(2026, 10, 31));
        return a;
    }
}
