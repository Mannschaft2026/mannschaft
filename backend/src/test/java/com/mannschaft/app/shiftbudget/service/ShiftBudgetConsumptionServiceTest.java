package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.port.ShiftBudgetPublicationPort;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ShiftBudgetConsumptionService} 単体テスト（Phase 9-β / 設計書 §11.1）。
 *
 * <p>CMP-260909-2152 で記録・取消はロック順（スケジュール行 FOR UPDATE → 割当 → 消化 → 締めイベント。CMP-261021-0718 と統合）・遅延記録・
 * 締めイベントの印を伴う実DBの挙動になったため、記録・取消の判定表と並行は実DBの試験
 * （{@code closeperiod} パッケージの {@code ClosePeriodConcurrencyIT}・{@code ClosePeriodCloseIT}・
 * {@code ClosePeriodStageIT}）で検証する。本単体テストは、副作用の前に拒否する入口検証と勤務時間の計算だけを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftBudgetConsumptionService 単体テスト")
class ShiftBudgetConsumptionServiceTest {

    private static final Long ALLOCATION_ID = 42L;
    private static final Long SHIFT_ID = 5L;
    private static final Long SLOT_ID = 7L;
    private static final Long USER_ID = 100L;
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 11, 4);
    private static final Clock FIXED_WALL_CLOCK = Clock.fixed(Instant.parse("2026-11-04T00:00:00Z"), java.time.ZoneOffset.UTC);

    @Mock
    private ShiftBudgetConsumptionRepository consumptionRepository;
    @Mock
    private ShiftBudgetAllocationRepository allocationRepository;
    @Mock
    private ShiftBudgetMonthlyCloseEventRepository eventRepository;
    @Mock
    private ShiftBudgetRecordDeferralRepository deferralRepository;
    @Mock
    private ShiftBudgetRateQueryRepository rateQueryRepository;
    @Mock
    private ShiftBudgetFailedEventService failedEventService;
    @Mock
    private ShiftBudgetLockStepHooks hooks;
    @Mock
    private ShiftBudgetPublicationPort publicationPort;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService correctionQueryService;

    private ShiftBudgetConsumptionService service;

    @BeforeEach
    void setUp() {
        service = new ShiftBudgetConsumptionService(consumptionRepository, allocationRepository, eventRepository,
                deferralRepository, rateQueryRepository, failedEventService, hooks, new ObjectMapper(), publicationPort,
                FIXED_WALL_CLOCK, transactionManager, correctionQueryService);
    }

    private void publishedAt(long generation) {
        lenient().when(publicationPort.lockPublication(SHIFT_ID)).thenReturn(Optional.of(
                new ShiftBudgetPublicationPort.PublicationState(generation, true, false)));
    }

    @Nested
    @DisplayName("recordSingleConsumption の入口検証")
    class RecordSingleConsumption {

        @org.junit.jupiter.params.ParameterizedTest(name = "rate={0} は IllegalArgumentException で拒否し、取消・INSERT・残高更新を一切しない")
        @org.junit.jupiter.params.provider.ValueSource(strings = {"0", "0.00", "-1", "-1200"})
        @DisplayName("時給が 0 以下は 0 円で記録せず拒否する (CMP-261115-1821)")
        void 時給0以下は副作用なしで拒否(String rate) {
            assertRejectedWithoutSideEffects(new BigDecimal(rate));
        }

        @Test
        @DisplayName("時給未設定 (rate=null) は 0 円で記録せず拒否する (CMP-261115-1821)")
        void 時給未設定は副作用なしで拒否() {
            assertRejectedWithoutSideEffects(null);
        }

        private void assertRejectedWithoutSideEffects(BigDecimal rate) {
            publishedAt(0L);
            assertThatThrownBy(() -> service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, rate, new BigDecimal("4.0"), WORK_DATE, 0L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("hourlyRate");

            // 親ロックの直後に拒否し、発見の SELECT すら行わない = 既存 PLANNED の取消・減算が起きない
            verifyNoInteractions(consumptionRepository, deferralRepository, eventRepository);
            verify(allocationRepository, never()).incrementConsumedAmount(any(), any());
            verify(allocationRepository, never()).decrementConsumedAmount(any(), any());
        }

        @Test
        @DisplayName("CMP-261021-0718: 現在の公開でない世代・不在の親は副作用なしで記録しない（時給の検証より前）")
        void 古い世代は副作用なしで不受理() {
            publishedAt(2L);
            assertThat(service.recordSingleConsumption(ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID,
                    null, new BigDecimal("4.0"), WORK_DATE, 1L))
                    .isEqualTo(ShiftBudgetConsumptionService.RecordResult.SKIPPED_NOT_PUBLISHED);
            when(publicationPort.lockPublication(99L)).thenReturn(Optional.empty());
            assertThat(service.recordSingleConsumption(ALLOCATION_ID, 99L, SLOT_ID, USER_ID,
                    new BigDecimal("1200"), new BigDecimal("4.0"), WORK_DATE, 0L))
                    .isEqualTo(ShiftBudgetConsumptionService.RecordResult.SKIPPED_NOT_PUBLISHED);
            verifyNoInteractions(consumptionRepository, allocationRepository, deferralRepository, eventRepository);
        }
    }

    /**
     * CMP-260909-2152 α Codex 全体検分 P2-1: 同じ割当・勤務日の再公開で、合計額が同じでも時給・勤務時間が変わったら
     * 消化行を作り直す（取消→再作成）。合計額だけで省略すると古い時給・勤務時間が残り、勤務時間集計・記録時給の表示が誤る。
     */
    @Nested
    @DisplayName("再公開の同内容判定（時給・勤務時間を含める）")
    class RepublishSameContent {

        private ShiftBudgetConsumptionEntity existing;

        @BeforeEach
        void stubLockedState() {
            existing = ShiftBudgetConsumptionEntity.builder()
                    .allocationId(ALLOCATION_ID).shiftId(SHIFT_ID).slotId(SLOT_ID).userId(USER_ID).workDate(WORK_DATE)
                    .hourlyRateSnapshot(new BigDecimal("1000.00")).hours(new BigDecimal("4.00"))
                    .amount(new BigDecimal("4000.00")).currency("JPY").status(ShiftBudgetConsumptionStatus.PLANNED)
                    .build();
            publishedAt(0L);
            when(consumptionRepository.findLiveAllocationIdsBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of(ALLOCATION_ID));
            when(allocationRepository.findByIdForUpdate(ALLOCATION_ID))
                    .thenReturn(Optional.of(mock(ShiftBudgetAllocationEntity.class)));
            when(consumptionRepository.lockLiveBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of(existing));
            lenient().when(consumptionRepository.cancelPlannedById(any(), any(), any())).thenReturn(1);
            lenient().when(allocationRepository.decrementConsumedAmount(any(), any())).thenReturn(1);
            lenient().when(allocationRepository.incrementConsumedAmount(any(), any())).thenReturn(1);
            // 親ロックの下で読み直す勤務枠（既定は 9:00〜13:00 の 4h。CMP-260909-2152 r20 P2: 枠が無ければ記録しない）
            lenient().when(rateQueryRepository.findSlotSchedule(SLOT_ID)).thenReturn(Optional.of(
                    new ShiftBudgetRateQueryRepository.SlotSchedule(WORK_DATE, LocalTime.of(9, 0), LocalTime.of(13, 0))));
        }

        @Test
        @DisplayName("1,000円×4h → 2,000円×2h（合計同額）は旧行を取消し、新しい時給・勤務時間で作り直す")
        void 合計同額でも時給と勤務時間が変われば作り直す() {
            when(rateQueryRepository.findSlotSchedule(SLOT_ID)).thenReturn(Optional.of(
                    new ShiftBudgetRateQueryRepository.SlotSchedule(WORK_DATE, LocalTime.of(9, 0), LocalTime.of(11, 0))));
            ShiftBudgetConsumptionService.RecordResult result = service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, new BigDecimal("2000"), new BigDecimal("2.0"), WORK_DATE, 0L);

            assertThat(result).isEqualTo(ShiftBudgetConsumptionService.RecordResult.RECORDED);
            verify(consumptionRepository).cancelPlannedById(eq(existing.getId()), eq(ShiftBudgetCancelReason.RE_PUBLISHED), any());
            verify(consumptionRepository).save(argThat((ShiftBudgetConsumptionEntity e) ->
                    e.getStatus() == ShiftBudgetConsumptionStatus.PLANNED
                            && e.getHourlyRateSnapshot().compareTo(new BigDecimal("2000")) == 0
                            && e.getHours().compareTo(new BigDecimal("2")) == 0
                            && e.getAmount().compareTo(new BigDecimal("4000")) == 0));
            verify(allocationRepository).decrementConsumedAmount(eq(ALLOCATION_ID),
                    argThat(a -> a.compareTo(new BigDecimal("4000")) == 0));
            verify(allocationRepository).incrementConsumedAmount(eq(ALLOCATION_ID),
                    argThat(a -> a.compareTo(new BigDecimal("4000")) == 0));
        }

        @Test
        @DisplayName("同じ公開世代で時給・勤務時間・金額・割当・勤務日がすべて同じなら何もしない（再配送。取消履歴を無意味に増やさない）")
        void 完全に同内容なら何もしない() {
            ShiftBudgetConsumptionService.RecordResult result = service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, new BigDecimal("1000"), new BigDecimal("4.0"), WORK_DATE, 0L);

            assertThat(result).isEqualTo(ShiftBudgetConsumptionService.RecordResult.UNCHANGED);
            assertThat(existing.getStatus()).isEqualTo(ShiftBudgetConsumptionStatus.PLANNED);
            verify(consumptionRepository, never()).save(any());
            verify(consumptionRepository, never()).saveAndFlush(any());
            verify(allocationRepository, never()).incrementConsumedAmount(any(), any());
            verify(allocationRepository, never()).decrementConsumedAmount(any(), any());
            verify(consumptionRepository, never()).cancelPlannedById(any(), any(), any());
        }

        @Test
        @DisplayName("CMP-261021-0718: 旧世代の PLANNED が掃除されずに残っていれば（機能 OFF 組織など）消さずに個別失敗にする")
        void 旧世代の残存は個別失敗() {
            publishedAt(1L);
            assertThatThrownBy(() -> service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, new BigDecimal("1000"), new BigDecimal("4.0"), WORK_DATE, 1L))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /**
     * CMP-260909-2152 Codex 検分 P2: 呼出側が最初に読んだ枠の勤務時間が、ロック後の勤務枠の現在の時刻と違えば記録せず、
     * 計上先の解決（と勤務時間の再計算）からやり直させる。勤務日が同じでも時刻だけ変わった枠を古い時間で記録しない。
     */
    @Nested
    @DisplayName("勤務枠の現在の時刻との照合")
    class SlotTimeChanged {

        @Test
        @DisplayName("同じ勤務日で 9:00-17:00（8h）→ 9:00-13:00（4h）へ変わっていたら、8h のまま記録せずやり直しを求める")
        void 時刻だけ変わった枠は古い勤務時間で記録しない() {
            publishedAt(0L);
            when(consumptionRepository.findLiveAllocationIdsBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of());
            when(allocationRepository.findByIdForUpdate(ALLOCATION_ID))
                    .thenReturn(Optional.of(mock(ShiftBudgetAllocationEntity.class)));
            when(consumptionRepository.lockLiveBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of());
            when(rateQueryRepository.findSlotSchedule(SLOT_ID)).thenReturn(Optional.of(
                    new ShiftBudgetRateQueryRepository.SlotSchedule(WORK_DATE, LocalTime.of(9, 0), LocalTime.of(13, 0))));

            assertThatThrownBy(() -> service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, new BigDecimal("1200"), new BigDecimal("8.00"), WORK_DATE, 0L))
                    .isInstanceOf(ShiftBudgetLockSetChangedException.class);

            verify(consumptionRepository, never()).save(any());
            verify(consumptionRepository, never()).saveAndFlush(any());
            verify(allocationRepository, never()).incrementConsumedAmount(any(), any());
        }
    }

    /**
     * CMP-260909-2152 r20 P2: 呼出側（公開リスナー・遅延記録の回収）が枠一覧を読んだ後、親ロックを取る前に枠が削除されたら、
     * 古い勤務日・時間で記録せず副作用なしでスキップする（残った PLANNED は既存の取消規則に任せる）。
     */
    @Nested
    @DisplayName("親ロック下で勤務枠が見つからない")
    class SlotDeleted {

        @Test
        @DisplayName("枠が無い・論理削除済みなら SKIPPED_SLOT_DELETED を返し、取消・INSERT・残高更新をしない")
        void 削除済みの枠は副作用なしでスキップ() {
            publishedAt(0L);
            when(consumptionRepository.findLiveAllocationIdsBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of());
            when(allocationRepository.findByIdForUpdate(ALLOCATION_ID))
                    .thenReturn(Optional.of(mock(ShiftBudgetAllocationEntity.class)));
            when(consumptionRepository.lockLiveBySlotAndUser(SLOT_ID, USER_ID)).thenReturn(List.of());
            when(rateQueryRepository.findSlotSchedule(SLOT_ID)).thenReturn(Optional.empty());

            assertThat(service.recordSingleConsumption(
                    ALLOCATION_ID, SHIFT_ID, SLOT_ID, USER_ID, new BigDecimal("1000"), new BigDecimal("8.00"), WORK_DATE, 0L))
                    .isEqualTo(ShiftBudgetConsumptionService.RecordResult.SKIPPED_SLOT_DELETED);

            verify(consumptionRepository, never()).save(any());
            verify(consumptionRepository, never()).saveAndFlush(any());
            verify(consumptionRepository, never()).cancelPlannedById(any(), any(), any());
            verify(allocationRepository, never()).incrementConsumedAmount(any(), any());
            verify(allocationRepository, never()).decrementConsumedAmount(any(), any());
            verifyNoInteractions(deferralRepository);
        }
    }

    /**
     * CMP-261021-0718 の再公開前の旧世代掃除を、α の取消経路（スケジュール行 → 割当 → 消化 → 締めイベント）で行う。
     */
    @Nested
    @DisplayName("再公開前の旧世代清掃")
    class PublicationCleanup {

        private ShiftBudgetConsumptionEntity planned(long id, Long allocationId, long generation) {
            return ShiftBudgetConsumptionEntity.builder().id(id).publicationGeneration(generation)
                    .allocationId(allocationId).shiftId(SHIFT_ID).slotId(SLOT_ID).userId(USER_ID + id).workDate(WORK_DATE)
                    .hourlyRateSnapshot(new BigDecimal("1200")).hours(new BigDecimal("4"))
                    .amount(new BigDecimal("4800.00")).currency("JPY").status(ShiftBudgetConsumptionStatus.PLANNED)
                    .build();
        }

        private ShiftBudgetAllocationEntity allocation(Long id, Long organizationId) {
            ShiftBudgetAllocationEntity allocation = mock(ShiftBudgetAllocationEntity.class);
            lenient().when(allocation.getId()).thenReturn(id);
            lenient().when(allocation.getOrganizationId()).thenReturn(organizationId);
            return allocation;
        }

        @Test
        @DisplayName("AC05/10 有効orgの旧世代だけをclaimし、OFF組織・現在世代の行と金額へ触れない。親を最初にロックする")
        void 有効な組織だけを掃除する() {
            publishedAt(2L);
            Long offAllocation = 43L;
            when(consumptionRepository.findLiveAllocationIdsByShift(SHIFT_ID)).thenReturn(List.of(ALLOCATION_ID, offAllocation));
            ShiftBudgetAllocationEntity enabledAllocation = allocation(ALLOCATION_ID, 1L);
            ShiftBudgetAllocationEntity disabledAllocation = allocation(offAllocation, 2L);
            when(allocationRepository.findByIdForUpdate(ALLOCATION_ID)).thenReturn(Optional.of(enabledAllocation));
            when(allocationRepository.findByIdForUpdate(offAllocation)).thenReturn(Optional.of(disabledAllocation));
            ShiftBudgetConsumptionEntity old = planned(1L, ALLOCATION_ID, 1L);
            ShiftBudgetConsumptionEntity offOld = planned(9L, offAllocation, 1L);
            ShiftBudgetConsumptionEntity current = planned(3L, ALLOCATION_ID, 2L);
            when(consumptionRepository.lockLiveByShift(SHIFT_ID)).thenReturn(List.of(old, offOld, current));
            when(consumptionRepository.cancelPlannedById(eq(1L), eq(ShiftBudgetCancelReason.RE_PUBLISHED), any()))
                    .thenReturn(1);
            when(allocationRepository.decrementConsumedAmount(ALLOCATION_ID, new BigDecimal("4800.00"))).thenReturn(1);

            var result = service.cancelOldPlannedForPublication(SHIFT_ID, 2L, Set.of(1L));

            assertThat(result.accepted()).isTrue();
            assertThat(result.cancellation().cancelled()).isEqualTo(1);
            assertThat(result.cancellation().cancelledByOrganization()).containsOnlyKeys(1L);
            assertThat(result.cancellation().cancelledAllocationOrganizations()).containsEntry(ALLOCATION_ID, 1L);
            verify(consumptionRepository, never()).cancelPlannedById(eq(9L), any(), any());
            verify(consumptionRepository, never()).cancelPlannedById(eq(3L), any(), any());
            var order = inOrder(publicationPort, allocationRepository, consumptionRepository);
            order.verify(publicationPort).lockPublication(SHIFT_ID);
            order.verify(allocationRepository).findByIdForUpdate(ALLOCATION_ID);
            order.verify(consumptionRepository).lockLiveByShift(SHIFT_ID);
            order.verify(consumptionRepository).cancelPlannedById(eq(1L), any(), any());
        }

        @Test
        @DisplayName("締め中（印付き）の旧世代は遅延し、CONFIRMED は取り消さない")
        void 印付きは遅延_CONFIRMEDは残す() {
            publishedAt(2L);
            when(consumptionRepository.findLiveAllocationIdsByShift(SHIFT_ID)).thenReturn(List.of(ALLOCATION_ID));
            ShiftBudgetAllocationEntity enabledAllocation = allocation(ALLOCATION_ID, 1L);
            when(allocationRepository.findByIdForUpdate(ALLOCATION_ID)).thenReturn(Optional.of(enabledAllocation));
            java.util.UUID eventId = java.util.UUID.randomUUID();
            ShiftBudgetConsumptionEntity marked = planned(1L, ALLOCATION_ID, 1L).toBuilder().closeEventId(eventId).build();
            ShiftBudgetConsumptionEntity confirmed = planned(2L, ALLOCATION_ID, 1L).toBuilder()
                    .status(ShiftBudgetConsumptionStatus.CONFIRMED).build();
            when(consumptionRepository.lockLiveByShift(SHIFT_ID)).thenReturn(List.of(marked, confirmed));
            var event = mock(com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity.class);
            when(event.getId()).thenReturn(eventId);
            when(event.getState()).thenReturn(com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState.PREPARED);
            when(eventRepository.findByIdForUpdate(eventId)).thenReturn(Optional.of(event));

            var result = service.cancelOldPlannedForPublication(SHIFT_ID, 2L, Set.of(1L));

            assertThat(result.accepted()).isTrue();
            assertThat(result.cancellation().cancelled()).isZero();
            assertThat(result.cancellation().deferred()).isEqualTo(1);
            verify(deferralRepository).insertPendingIgnore(any(), eq(SHIFT_ID), any());
            verify(consumptionRepository, never()).cancelPlannedById(any(), any(), any());
            verify(allocationRepository, never()).decrementConsumedAmount(any(), any());
            verifyNoInteractions(failedEventService);
        }

        @Test
        @DisplayName("AC05/14 有効な公開で対象0件ならacceptedを維持する")
        void 対象0件は正常な掃除完了() {
            publishedAt(2L);
            when(consumptionRepository.findLiveAllocationIdsByShift(SHIFT_ID)).thenReturn(List.of());

            var result = service.cancelOldPlannedForPublication(SHIFT_ID, 2L, Set.of(1L));

            assertThat(result.accepted()).isTrue();
            assertThat(result.cancellation().cancelled()).isZero();
            verifyNoInteractions(allocationRepository);
        }

        @Test
        @DisplayName("AC03/14 親不在・古い世代は不受理で掃除も新記録も始めない")
        void 親不在は不受理() {
            when(publicationPort.lockPublication(SHIFT_ID)).thenReturn(Optional.empty());

            var result = service.cancelOldPlannedForPublication(SHIFT_ID, 2L, Set.of(1L));

            assertThat(result.accepted()).isFalse();
            assertThat(result.cancellation().cancelled()).isZero();
            verifyNoInteractions(consumptionRepository, allocationRepository);
        }
    }

    @Nested
    @DisplayName("calculateHours (深夜跨ぎ)")
    class CalculateHours {

        @Test
        @DisplayName("通常: 09:00-13:00 → 4.00h")
        void 通常時間() {
            BigDecimal h = ShiftBudgetConsumptionService.calculateHours(
                    LocalTime.of(9, 0), LocalTime.of(13, 0));
            assertThat(h).isEqualByComparingTo("4.00");
        }

        @Test
        @DisplayName("深夜跨ぎ: 22:00-03:00 → 5.00h (翌日扱い)")
        void 深夜跨ぎ() {
            BigDecimal h = ShiftBudgetConsumptionService.calculateHours(
                    LocalTime.of(22, 0), LocalTime.of(3, 0));
            assertThat(h).isEqualByComparingTo("5.00");
        }
    }
}
