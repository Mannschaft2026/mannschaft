package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.TodoCancelReason;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ShiftScheduleTodoArchiveService} のユニットテスト。F03.5 Phase 4-γ / CMP-261203-1211。
 *
 * <p>旧 {@code shift.service.ShiftArchivedTodoCancelService}（CMP-261203-0909 で ToDo ドメインへ移設）の試験を引き継ぎ、
 * 取消がシステム取消（理由 {@link TodoCancelReason#SHIFT_ARCHIVED}）であることを足した。シフト表が ARCHIVED のときだけ
 * 取り消すこと・完了済み／論理削除済みを触らないことは、クエリの条件なので実 DB の契約 IT
 * （{@code ShiftTodoCancelReasonContractIT}）で検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
class ShiftScheduleTodoArchiveServiceTest {

    @Mock
    private TodoRepository todoRepository;

    @InjectMocks
    private ShiftScheduleTodoArchiveService archiveService;

    private static final Long SCHEDULE_ID = 1L;

    @Nested
    @DisplayName("cancelForArchivedSchedule")
    class CancelForArchivedSchedule {

        @Test
        @DisplayName("OPEN / IN_PROGRESS の Todo を、理由 SHIFT_ARCHIVED のシステム取消にして saveAll する")
        void 未完了のTodoを理由付きで取り消す() {
            TodoEntity todo1 = buildShiftLinkedTodo(1L, TodoStatus.OPEN);
            TodoEntity todo2 = buildShiftLinkedTodo(2L, TodoStatus.IN_PROGRESS);
            given(todoRepository.lockOpenShiftLinkedTodosOfArchivedSchedule(SCHEDULE_ID))
                    .willReturn(List.of(todo1, todo2));

            int result = archiveService.cancelForArchivedSchedule(SCHEDULE_ID);

            assertThat(result).isEqualTo(2);
            assertThat(todo1.getStatus()).isEqualTo(TodoStatus.CANCELLED);
            assertThat(todo2.getStatus()).isEqualTo(TodoStatus.CANCELLED);
            assertThat(todo1.getCancelReason()).isEqualTo(TodoCancelReason.SHIFT_ARCHIVED);
            assertThat(todo2.getCancelReason()).isEqualTo(TodoCancelReason.SHIFT_ARCHIVED);
            verify(todoRepository).saveAll(List.of(todo1, todo2));
        }

        @Test
        @DisplayName("対象が 0 件（シフト表が ARCHIVED でない場合を含む）なら saveAll を呼ばずに 0 を返す")
        void 対象なしは処理なし() {
            given(todoRepository.lockOpenShiftLinkedTodosOfArchivedSchedule(SCHEDULE_ID))
                    .willReturn(List.of());

            int result = archiveService.cancelForArchivedSchedule(SCHEDULE_ID);

            assertThat(result).isZero();
            verify(todoRepository, never()).saveAll(any());
        }
    }

    /**
     * アーカイブ解除による再開（CMP-261203-1211 PR-2）。述語（理由・割当・生存）は SQL なので契約 IT
     * （{@code ShiftScheduleUnarchiveContractIT}）で実 DB 検証し、ここでは「終わった枠を除く」Java 側の判定と保存を固定する。
     */
    @Nested
    @DisplayName("reopenForUnarchivedSchedule")
    class ReopenForUnarchivedSchedule {

        /** 2026-12-05 12:00 JST（= 03:00 UTC）。 */
        private final java.time.Clock fixed = java.time.Clock.fixed(
                java.time.Instant.parse("2026-12-05T03:00:00Z"), java.time.ZoneOffset.UTC);

        @org.junit.jupiter.api.BeforeEach
        void setClock() {
            ReflectionTestUtils.setField(archiveService, "clock", fixed);
        }

        private List<Object[]> rows(Object[]... rows) {
            return java.util.Arrays.asList(rows);
        }

        private Object[] row(long todoId, java.time.LocalDate date, java.time.LocalTime end, boolean nextDay) {
            return new Object[]{todoId, java.sql.Date.valueOf(date), java.sql.Time.valueOf(end), nextDay};
        }

        @Test
        @DisplayName("終わっていない枠の ToDo だけ OPEN に戻して保存する（終了時刻ちょうど・過去の枠・翌日終了で終わった枠は戻さない）")
        void 終わっていない枠だけ再開する() {
            TodoEntity future = cancelled(1L);
            TodoEntity laterToday = cancelled(2L);
            given(todoRepository.lockReopenableTodosOfPublishedSchedule(SCHEDULE_ID)).willReturn(rows(
                    row(1L, java.time.LocalDate.of(2026, 12, 6), java.time.LocalTime.of(12, 0), false),
                    row(2L, java.time.LocalDate.of(2026, 12, 5), java.time.LocalTime.of(12, 1), false),
                    row(3L, java.time.LocalDate.of(2026, 12, 5), java.time.LocalTime.of(12, 0), false),
                    row(4L, java.time.LocalDate.of(2026, 12, 4), java.time.LocalTime.of(9, 0), false),
                    row(5L, java.time.LocalDate.of(2026, 12, 4), java.time.LocalTime.of(0, 0), true)));
            given(todoRepository.findAllById(List.of(1L, 2L))).willReturn(List.of(future, laterToday));

            int result = archiveService.reopenForUnarchivedSchedule(SCHEDULE_ID);

            assertThat(result).isEqualTo(2);
            assertThat(future.getStatus()).isEqualTo(TodoStatus.OPEN);
            assertThat(future.getCancelReason()).isNull();
            assertThat(laterToday.getStatus()).isEqualTo(TodoStatus.OPEN);
            verify(todoRepository).saveAll(List.of(future, laterToday));
        }

        @Test
        @DisplayName("対象が 0 件（シフト表が PUBLISHED でない場合を含む）や全て終わった枠なら、何も読み込まず保存もしない")
        void 対象なしは処理なし() {
            given(todoRepository.lockReopenableTodosOfPublishedSchedule(SCHEDULE_ID)).willReturn(rows(
                    row(4L, java.time.LocalDate.of(2026, 12, 4), java.time.LocalTime.of(9, 0), false)));

            int result = archiveService.reopenForUnarchivedSchedule(SCHEDULE_ID);

            assertThat(result).isZero();
            verify(todoRepository, never()).findAllById(any());
            verify(todoRepository, never()).saveAll(any());
        }

        @Test
        @DisplayName("影響件数（再開）は実行時と同じ終了判定で数える")
        void 影響件数は同じ判定で数える() {
            given(todoRepository.findReopenableTodoRowsOfSchedule(SCHEDULE_ID)).willReturn(rows(
                    row(1L, java.time.LocalDate.of(2026, 12, 6), java.time.LocalTime.of(12, 0), false),
                    row(4L, java.time.LocalDate.of(2026, 12, 4), java.time.LocalTime.of(9, 0), false)));

            assertThat(archiveService.countReopenableForSchedule(SCHEDULE_ID)).isEqualTo(1);
        }

        private TodoEntity cancelled(Long id) {
            TodoEntity todo = buildShiftLinkedTodo(id, TodoStatus.OPEN);
            todo.cancelBySystem(TodoCancelReason.SHIFT_ARCHIVED);
            return todo;
        }
    }

    private TodoEntity buildShiftLinkedTodo(Long id, TodoStatus status) {
        TodoEntity entity = TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(10L)
                .title("シフト自動作成Todo")
                .status(status)
                .priority(TodoPriority.MEDIUM)
                .createdBy(1L)
                .sortOrder(0)
                .build();
        ReflectionTestUtils.setField(entity, "id", id);
        ReflectionTestUtils.setField(entity, "linkedShiftSlotId", id * 100L);
        return entity;
    }
}
