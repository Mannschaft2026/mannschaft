package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-260909-2152 Codex 検分 r13 P1: チーム割当の未計上勤務は、チームが割当の組織に現在 ACTIVE で加盟していることを必須にして
 * 勤務枠を読む（過去の割当を現在の勤務情報へのアクセス権として残さない）。実 DB の絞り込みは {@code ClosePeriodR13IT}。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-260909-2152 r13 P1 未計上勤務はチームの現在の加盟を組織で絞る")
class ShiftBudgetUncountedShiftServiceR13Test {

    private static final Long ORG_ID = 10L;
    private static final Long TEAM_ID = 77L;
    private static final Long ALLOCATION_ID = 1L;
    private static final YearMonth APR = YearMonth.of(2026, 4);

    @Mock private ShiftBudgetAllocationRepository allocationRepository;
    @Mock private ShiftBudgetMonthlyCloseEventRepository eventRepository;
    @Mock private ShiftBudgetConsumptionRepository consumptionRepository;
    @Mock private ShiftBudgetRateQueryRepository rateQueryRepository;
    @Mock private ShiftBudgetClosePeriodResolver periodResolver;

    @Test
    @DisplayName("チーム割当の勤務枠の取得に割当の組織 ID を渡す（組織への現在の ACTIVE 加盟で絞る）")
    void チーム割当は組織で絞って勤務枠を読む() {
        ShiftBudgetAllocationEntity allocation = mock(ShiftBudgetAllocationEntity.class);
        lenient().when(allocation.getId()).thenReturn(ALLOCATION_ID);
        lenient().when(allocation.getOrganizationId()).thenReturn(ORG_ID);
        lenient().when(allocation.getTeamId()).thenReturn(TEAM_ID);
        lenient().when(allocation.getPeriodStart()).thenReturn(LocalDate.of(2026, 4, 1));
        lenient().when(allocation.getPeriodEnd()).thenReturn(LocalDate.of(2026, 4, 30));
        when(allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(ALLOCATION_ID, ORG_ID))
                .thenReturn(Optional.of(allocation));
        ShiftBudgetMonthlyCloseEventRepository.EventKeyRow row = mock(ShiftBudgetMonthlyCloseEventRepository.EventKeyRow.class);
        lenient().when(row.getTargetMonth()).thenReturn("2026-04");
        lenient().when(row.getState()).thenReturn(ShiftBudgetCloseEventState.CLOSED);
        when(eventRepository.findActiveKeys(List.of(ALLOCATION_ID))).thenReturn(List.of(row));
        when(periodResolver.resolve(ORG_ID, APR)).thenReturn(new ShiftBudgetClosePeriodResolver.ResolvedPeriod(
                APR, LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30), 0, true));

        new ShiftBudgetUncountedShiftService(allocationRepository, eventRepository, consumptionRepository,
                rateQueryRepository, periodResolver, new ObjectMapper()).list(ORG_ID, ALLOCATION_ID, APR);

        verify(rateQueryRepository).findPublishedSlotsForTeam(ORG_ID, TEAM_ID, LocalDate.of(2026, 4, 1),
                LocalDate.of(2026, 4, 30));
    }
}
