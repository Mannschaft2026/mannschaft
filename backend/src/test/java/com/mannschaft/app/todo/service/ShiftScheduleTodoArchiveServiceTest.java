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
