package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shiftbudget.ShiftBudgetCloseActorKind;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetClosePeriodEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosePeriodRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CMP-260909-2152 PR-α Codex 検分 r16 P3-5: Prepare の勤務日追従で、移動先が締め済み期間かの判定を消化行ごとに照会しない
 * （割当の CLOSED 期間を一括で取り、メモリ上で判定する。BACKEND_CODING_CONVENTION のループ内単件取得禁止）。
 *
 * <p>実装前の red 理由: 割当内で日付が変わった消化行ごとに {@code findCoveringDate} を発行し、照会回数が件数に比例する。</p>
 */
@DisplayName("CMP-260909-2152 α r16 P3-5 Prepare の締め済み判定の一括取得")
class ShiftBudgetCloseStageServiceR16Test {

    private static final Long ALLOCATION_ID = 10L;
    private static final Long ORG_ID = 1L;
    private static final YearMonth MAY = YearMonth.of(2026, 5);

    @BeforeEach
    void setUp() {
        ShiftBudgetCloseActorContext.set(ShiftBudgetCloseActorKind.BATCH, null);
    }

    @AfterEach
    void tearDown() {
        ShiftBudgetCloseActorContext.clear();
    }

    /** 割当内で日付が変わった消化行を n 件持つ Prepare を実行し、締めイベント Repository への照会回数を返す。 */
    private int eventRepositoryCalls(int movedRows) {
        ShiftBudgetAllocationRepository allocationRepository = mock(ShiftBudgetAllocationRepository.class);
        ShiftBudgetConsumptionRepository consumptionRepository = mock(ShiftBudgetConsumptionRepository.class);
        ShiftBudgetMonthlyCloseEventRepository eventRepository = mock(ShiftBudgetMonthlyCloseEventRepository.class);
        ShiftBudgetClosePeriodRepository periodRepository = mock(ShiftBudgetClosePeriodRepository.class);
        ShiftBudgetRateQueryRepository rateQueryRepository = mock(ShiftBudgetRateQueryRepository.class);
        ShiftBudgetCloseStageService service = new ShiftBudgetCloseStageService(allocationRepository,
                consumptionRepository, eventRepository, periodRepository, rateQueryRepository,
                mock(ShiftBudgetFailedEventService.class), mock(ShiftBudgetLockStepHooks.class));

        ShiftBudgetAllocationEntity allocation = ShiftBudgetAllocationEntity.builder().id(ALLOCATION_ID)
                .organizationId(ORG_ID).teamId(2L).fiscalYearId(3L).budgetCategoryId(4L)
                .periodStart(LocalDate.of(2026, 4, 1)).periodEnd(LocalDate.of(2026, 5, 31))
                .allocatedAmount(new BigDecimal("100000")).consumedAmount(BigDecimal.ZERO)
                .confirmedAmount(BigDecimal.ZERO).currency("JPY").createdBy(5L).version(0L).build();
        when(allocationRepository.findByIdForUpdate(ALLOCATION_ID)).thenReturn(Optional.of(allocation));
        when(periodRepository.findByOrganizationIdAndPeriodKey(ORG_ID, MAY.toString())).thenReturn(Optional.of(
                ShiftBudgetClosePeriodEntity.builder().organizationId(ORG_ID).periodKey(MAY.toString())
                        .periodStart(LocalDate.of(2026, 5, 1)).periodEnd(LocalDate.of(2026, 5, 31)).closingDay(0)
                        .build()));
        when(eventRepository.findActiveForUpdate(eq(ALLOCATION_ID), anyString())).thenReturn(Optional.empty());
        when(eventRepository.saveAndFlush(any(ShiftBudgetMonthlyCloseEventEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        List<ShiftBudgetConsumptionEntity> rows = new ArrayList<>();
        List<Object[]> slotDates = new ArrayList<>();
        for (int i = 0; i < movedRows; i++) {
            long slotId = 100L + i;
            rows.add(ShiftBudgetConsumptionEntity.builder().id(1000L + i).allocationId(ALLOCATION_ID).shiftId(50L)
                    .slotId(slotId).userId(7L).workDate(LocalDate.of(2026, 5, 10))
                    .hourlyRateSnapshot(new BigDecimal("1000")).hours(new BigDecimal("8")).amount(new BigDecimal("8000"))
                    .currency("JPY").status(ShiftBudgetConsumptionStatus.PLANNED).recordedAt(LocalDateTime.now())
                    .build());
            // 割当内の別の日（2026-05-20）へ移動した
            slotDates.add(new Object[] {slotId, LocalDate.of(2026, 5, 20)});
        }
        when(consumptionRepository.lockUnmarkedPlanned(ALLOCATION_ID)).thenReturn(rows);
        when(rateQueryRepository.findSlotDates(anyCollection())).thenReturn(slotDates);

        ShiftBudgetCloseStageService.PrepareResult result = service.prepare(ALLOCATION_ID, MAY);

        assertThat(result.lineCount()).as("移動先は未締めの期間なので全件を締め対象にする").isEqualTo(movedRows);
        return Mockito.mockingDetails(eventRepository).getInvocations().size();
    }

    @Test
    @DisplayName("割当内で日付が変わった消化行が1件でも5件でも、締めイベント Repository への照会回数は同じ（行ごとの単件照会をしない）")
    void 移動先の締め済み判定は件数に比例して照会しない() {
        int one = eventRepositoryCalls(1);
        int five = eventRepositoryCalls(5);

        assertThat(five).as("1件のとき %d 回", one).isEqualTo(one);
    }
}
