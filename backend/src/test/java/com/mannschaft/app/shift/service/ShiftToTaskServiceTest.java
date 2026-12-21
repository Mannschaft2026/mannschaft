package com.mannschaft.app.shift.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.CreateResult;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.SlotAssignee;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ShiftToTaskService} のユニットテスト。F03.5 Phase 4-β / CMP-261202-1521。
 *
 * <p>CMP-261202-1521 で設計を改めた: シフト側は枠の担当者を値（{@link SlotAssignee}）に組み立てて、ToDo ドメインの
 * {@link ShiftSlotTodoCreateService} を呼ぶだけにする。ToDo の組み立て・重複判定（事前の存在確認）・TX・衝突耐性は
 * ToDo 側の責務で、実 MySQL での検証は {@code ShiftPublishTodoCreationContractIT}。
 * 旧設計の「Repository が DataIntegrityViolation を投げたらスキップ」は Repository が mock のため制約違反に届かない空振りの
 * テストだったので、「作成 Service が結果を返せば例外にしない」に差し替えた。</p>
 */
@ExtendWith(MockitoExtension.class)
class ShiftToTaskServiceTest {

    @Mock private ShiftSlotRepository slotRepository;
    /** シフト側が TodoRepository を直接引かないことの確認用（出陣後は ShiftToTaskService の依存から消える）。 */
    @Mock private TodoRepository todoRepository;
    @Mock private ShiftSlotTodoCreateService todoCreateService;
    @Spy  private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private ShiftToTaskService shiftToTaskService;

    @Nested
    @DisplayName("createTodosForSchedule")
    class CreateTodosForSchedule {

        @Test
        @DisplayName("割り当てユーザーありスロット → 枠×担当者の値を作成 Service へ渡す（TodoRepository は触らない）")
        void 割り当てあり_作成Serviceへ値を渡す() {
            ShiftSlotEntity slot = buildSlot(1L, "[10, 20]");
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot));
            given(todoCreateService.createMissingPersonalTodos(anyList(), eq(999L)))
                    .willReturn(new CreateResult(2, 0, 0));

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<SlotAssignee>> captor = ArgumentCaptor.forClass(List.class);
            verify(todoCreateService).createMissingPersonalTodos(captor.capture(), eq(999L));
            assertThat(captor.getValue()).containsExactly(
                    new SlotAssignee(1L, 10L, LocalDate.of(2026, 6, 1), LocalTime.of(9, 0), LocalTime.of(18, 0), false),
                    new SlotAssignee(1L, 20L, LocalDate.of(2026, 6, 1), LocalTime.of(9, 0), LocalTime.of(18, 0), false));
            verifyNoInteractions(todoRepository);
        }

        @Test
        @DisplayName("日跨ぎの枠 → endsNextDay=true を渡す（終了判定は翌日の終了時刻で行うため）")
        void 日跨ぎ_endsNextDayを渡す() {
            ShiftSlotEntity slot = ShiftSlotEntity.builder()
                    .scheduleId(100L)
                    .slotDate(LocalDate.of(2026, 6, 1))
                    .startTime(LocalTime.of(22, 0))
                    .endTime(LocalTime.of(7, 0))
                    .endsNextDay(true)
                    .assignedUserIds("[10]")
                    .build();
            ReflectionTestUtils.setField(slot, "id", 3L);
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot));
            given(todoCreateService.createMissingPersonalTodos(anyList(), eq(999L)))
                    .willReturn(new CreateResult(1, 0, 0));

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<SlotAssignee>> captor = ArgumentCaptor.forClass(List.class);
            verify(todoCreateService).createMissingPersonalTodos(captor.capture(), eq(999L));
            assertThat(captor.getValue()).containsExactly(
                    new SlotAssignee(3L, 10L, LocalDate.of(2026, 6, 1), LocalTime.of(22, 0), LocalTime.of(7, 0), true));
        }

        @Test
        @DisplayName("複数スロット → 全スロットの全担当者を 1 回の呼び出しで渡す")
        void 複数スロット_まとめて渡す() {
            ShiftSlotEntity slot1 = buildSlot(1L, "[10, 20]");
            ShiftSlotEntity slot2 = buildSlot(2L, "[10]");
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot1, slot2));
            given(todoCreateService.createMissingPersonalTodos(anyList(), eq(999L)))
                    .willReturn(new CreateResult(3, 0, 0));

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<SlotAssignee>> captor = ArgumentCaptor.forClass(List.class);
            verify(todoCreateService).createMissingPersonalTodos(captor.capture(), eq(999L));
            assertThat(captor.getValue()).extracting(SlotAssignee::slotId, SlotAssignee::userId)
                    .containsExactly(
                            tuple(1L, 10L),
                            tuple(1L, 20L),
                            tuple(2L, 10L));
        }

        @Test
        @DisplayName("assignedUserIds が空のスロット → 作成 Service を呼ばない")
        void 割り当てなし_スキップされる() {
            ShiftSlotEntity slot = buildSlot(1L, "[]");
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot));

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            verify(todoCreateService, never()).createMissingPersonalTodos(any(), any());
        }

        @Test
        @DisplayName("スロットが 0 件 → 作成 Service を呼ばない")
        void スロットなし_呼ばない() {
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of());

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            verify(todoCreateService, never()).createMissingPersonalTodos(any(), any());
        }

        @Test
        @DisplayName("作成 Service が失敗件数つきの結果を返しても例外にしない（1 組の失敗で公開後処理を落とさない）")
        void 失敗件数が返っても例外にしない() {
            ShiftSlotEntity slot = buildSlot(1L, "[10, 20]");
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot));
            given(todoCreateService.createMissingPersonalTodos(anyList(), eq(999L)))
                    .willReturn(new CreateResult(1, 0, 1));

            assertThatCode(() -> shiftToTaskService.createTodosForSchedule(100L, 1L, 999L))
                    .doesNotThrowAnyException();

            verify(todoCreateService).createMissingPersonalTodos(anyList(), eq(999L));
        }

        @Test
        @DisplayName("assignedUserIds が null のスロット → 作成 Service を呼ばない")
        void assignedUserIdsがnull_スキップ() {
            ShiftSlotEntity slot = buildSlot(1L, null);
            given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(100L))
                    .willReturn(List.of(slot));

            shiftToTaskService.createTodosForSchedule(100L, 1L, 999L);

            verify(todoCreateService, never()).createMissingPersonalTodos(any(), any());
        }
    }

    private ShiftSlotEntity buildSlot(Long id, String assignedUserIds) {
        ShiftSlotEntity slot = ShiftSlotEntity.builder()
                .scheduleId(100L)
                .slotDate(LocalDate.of(2026, 6, 1))
                .startTime(LocalTime.of(9, 0))
                .endTime(LocalTime.of(18, 0))
                .assignedUserIds(assignedUserIds)
                .build();
        ReflectionTestUtils.setField(slot, "id", id);
        return slot;
    }
}
