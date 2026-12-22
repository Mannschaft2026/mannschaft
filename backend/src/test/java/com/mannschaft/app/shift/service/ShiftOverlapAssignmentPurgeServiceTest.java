package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.PurgeSummary;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.PendingAftermath;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.SchedulePurgeResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261125-2115 検分差し戻し（重大 1・2）— 既存の重なり割当の一回きり削除の走査役
 * {@link ShiftOverlapAssignmentPurgeService} の失敗の扱いを固定する単体テスト。
 *
 * <ul>
 *   <li>重大 2: 1 つのシフト表で例外が出ても、他のシフト表の処理と後始末（completeAftermath）を止めない。
 *       失敗したシフト表の ID を Summary に残す</li>
 *   <li>重大 1: 予算消化・ToDo の取消に失敗した組は {@code aftermath_completed_at} を埋めない（次の実行で再試行）</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261125-2115 重なり割当削除の走査役: 失敗の隔離と後始末の再試行")
class ShiftOverlapAssignmentPurgeServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);

    @Mock
    private ShiftSlotRepository slotRepository;
    @Mock
    private ShiftOverlapAssignmentPurgeWorker worker;
    @Mock
    private ShiftAssignmentRemovalAftermathService aftermathService;

    @InjectMocks
    private ShiftOverlapAssignmentPurgeService service;

    @Test
    @DisplayName("重大2: k 番目のシフト表で例外が出ても、前後のシフト表は処理され、失敗した表の ID と件数が Summary に残り、後始末は必ず走る")
    void 一つの表の例外で全体が止まらない() {
        when(slotRepository.findScheduleIdsWithOverlappingAssignments()).thenReturn(List.of(1L, 2L, 3L));
        when(worker.purgeSchedule(1L, TODAY)).thenReturn(new SchedulePurgeResult(1, 0));
        when(worker.purgeSchedule(2L, TODAY)).thenThrow(new IllegalStateException("boom"));
        when(worker.purgeSchedule(3L, TODAY)).thenReturn(new SchedulePurgeResult(2, 1));
        UUID record = UUID.randomUUID();
        when(worker.findPendingAftermath()).thenReturn(List.of(new PendingAftermath(record, 10L, 100L, 7L, false)));
        when(aftermathService.cancelForRemovedAssignments(10L, 100L, List.of(7L), null))
                .thenReturn(new ShiftAssignmentRemovalAftermathService.Result(1, 1, Set.of()));

        PurgeSummary summary = service.purge(TODAY);

        verify(worker).purgeSchedule(3L, TODAY);
        assertThat(summary.purgedPairs()).isEqualTo(3);
        assertThat(summary.recordedOnlyPairs()).isEqualTo(1);
        assertThat(summary.failedScheduleIds()).containsExactly(2L);
        assertThat(summary.aftermathCompleted()).isEqualTo(1);
        assertThat(summary.aftermathFailedPairs()).isZero();
        assertThat(summary.hasFailures()).isTrue();
        verify(worker).completeAftermath(eq(record), eq(1), anyInt(), eq(1));
    }

    @Test
    @DisplayName("重大2: 走査の途中で想定外の例外（表の外）が出ても、後始末は finally で走る")
    void 走査の例外でも後始末は走る() {
        when(slotRepository.findScheduleIdsWithOverlappingAssignments()).thenReturn(List.of(1L));
        when(worker.purgeSchedule(1L, TODAY)).thenThrow(new OutOfMemoryErrorLike());
        when(worker.findPendingAftermath()).thenReturn(List.of());

        try {
            service.purge(TODAY);
        } catch (RuntimeException ignored) {
            // 表ごとの隔離で捕まえられる例外なので、ここへは来ない想定。来ても後始末が走っていればよい。
        }

        verify(worker).findPendingAftermath();
    }

    @Test
    @DisplayName("重大1: 予算消化の取消に失敗した組は完了にしない（aftermath_completed_at を埋めない）。件数は Summary に残る")
    void 取消失敗の組は完了にしない() {
        when(slotRepository.findScheduleIdsWithOverlappingAssignments()).thenReturn(List.of());
        UUID failed = UUID.randomUUID();
        UUID ok = UUID.randomUUID();
        when(worker.findPendingAftermath()).thenReturn(List.of(
                new PendingAftermath(failed, 10L, 100L, 7L, false),
                new PendingAftermath(ok, 10L, 101L, 8L, false)));
        when(aftermathService.cancelForRemovedAssignments(10L, 100L, List.of(7L), null))
                .thenReturn(new ShiftAssignmentRemovalAftermathService.Result(0, 1, Set.of(7L)));
        when(aftermathService.cancelForRemovedAssignments(10L, 101L, List.of(8L), null))
                .thenReturn(new ShiftAssignmentRemovalAftermathService.Result(1, 0, Set.of()));

        PurgeSummary summary = service.purge(TODAY);

        verify(worker, never()).completeAftermath(eq(failed), anyInt(), anyInt(), anyInt());
        verify(worker).completeAftermath(eq(ok), eq(1), anyInt(), eq(0));
        assertThat(summary.aftermathCompleted()).isEqualTo(1);
        assertThat(summary.aftermathFailedPairs()).isEqualTo(1);
        assertThat(summary.hasFailures()).isTrue();
    }

    @Test
    @DisplayName("重大1: 後始末そのものが例外を投げても、その組は完了にせず、次の組へ進む")
    void 後始末の例外でも次の組へ進む() {
        when(slotRepository.findScheduleIdsWithOverlappingAssignments()).thenReturn(List.of());
        UUID failed = UUID.randomUUID();
        UUID ok = UUID.randomUUID();
        when(worker.findPendingAftermath()).thenReturn(List.of(
                new PendingAftermath(failed, 10L, 100L, 7L, false),
                new PendingAftermath(ok, 10L, 101L, 8L, false)));
        when(aftermathService.cancelForRemovedAssignments(10L, 100L, List.of(7L), null))
                .thenThrow(new IllegalStateException("db down"));
        when(aftermathService.cancelForRemovedAssignments(10L, 101L, List.of(8L), null))
                .thenReturn(new ShiftAssignmentRemovalAftermathService.Result(0, 0, Set.of()));

        PurgeSummary summary = service.purge(TODAY);

        verify(worker, never()).completeAftermath(eq(failed), anyInt(), anyInt(), anyInt());
        verify(worker).completeAftermath(any(UUID.class), eq(0), anyInt(), eq(0));
        assertThat(summary.aftermathFailedPairs()).isEqualTo(1);
    }

    @Test
    @DisplayName("失敗が無ければ hasFailures は false")
    void 失敗なし() {
        when(slotRepository.findScheduleIdsWithOverlappingAssignments()).thenReturn(List.of(1L));
        when(worker.purgeSchedule(1L, TODAY)).thenReturn(new SchedulePurgeResult(1, 0));
        when(worker.findPendingAftermath()).thenReturn(List.of());

        PurgeSummary summary = service.purge(TODAY);

        assertThat(summary.hasFailures()).isFalse();
        assertThat(summary.failedScheduleIds()).isEmpty();
    }

    /** 表ごとの隔離が RuntimeException 全般を捕まえることを示すための、業務と無関係な実行時例外。 */
    private static final class OutOfMemoryErrorLike extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
