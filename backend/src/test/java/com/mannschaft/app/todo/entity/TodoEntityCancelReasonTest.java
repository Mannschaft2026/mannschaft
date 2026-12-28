package com.mannschaft.app.todo.entity;

import com.mannschaft.app.todo.TodoCancelReason;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261203-1211 PR-1: {@link TodoEntity} の「システムによる取消の理由」（{@code cancel_reason}）の不変条件。
 *
 * <ul>
 *   <li>理由が入るのは {@link TodoEntity#cancelBySystem} で CANCELLED にしたときだけ</li>
 *   <li>本人の操作（{@link TodoEntity#changeStatus}）で CANCELLED にしたときは NULL</li>
 *   <li>CANCELLED 以外へ移ると NULL に戻る</li>
 * </ul>
 */
@DisplayName("CMP-261203-1211 TodoEntity の取消理由の不変条件")
class TodoEntityCancelReasonTest {

    private static final Long USER_ID = 7L;

    @ParameterizedTest
    @EnumSource(TodoCancelReason.class)
    @DisplayName("cancelBySystem で CANCELLED になり、理由が入る")
    void cancelBySystem_未完了のToDo_CANCELLEDになり理由が入る(TodoCancelReason reason) {
        TodoEntity todo = todo(TodoStatus.OPEN, null);

        todo.cancelBySystem(reason);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.CANCELLED);
        assertThat(todo.getCancelReason()).isEqualTo(reason);
    }

    @Test
    @DisplayName("cancelBySystem は IN_PROGRESS からも CANCELLED にし、理由が入る")
    void cancelBySystem_IN_PROGRESS_CANCELLEDになり理由が入る() {
        TodoEntity todo = todo(TodoStatus.IN_PROGRESS, null);

        todo.cancelBySystem(TodoCancelReason.SHIFT_UNASSIGNED);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.CANCELLED);
        assertThat(todo.getCancelReason()).isEqualTo(TodoCancelReason.SHIFT_UNASSIGNED);
    }

    @Test
    @DisplayName("cancelBySystem に理由 NULL は渡せない（理由の無いシステム取消を作らない）")
    void cancelBySystem_理由NULL_拒否される() {
        TodoEntity todo = todo(TodoStatus.OPEN, null);

        assertThatThrownBy(() -> todo.cancelBySystem(null)).isInstanceOf(NullPointerException.class);
        assertThat(todo.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("本人の changeStatus(CANCELLED) では理由は NULL")
    void changeStatus_本人がCANCELLED_理由はNULL() {
        TodoEntity todo = todo(TodoStatus.OPEN, null);

        todo.changeStatus(TodoStatus.CANCELLED, USER_ID);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.CANCELLED);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("システム取消済みでも、changeStatus(CANCELLED) で上書きすると理由は NULL になる")
    void changeStatus_システム取消済みをCANCELLEDで上書き_理由はNULL() {
        TodoEntity todo = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_ARCHIVED);

        todo.changeStatus(TodoStatus.CANCELLED, USER_ID);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.CANCELLED);
        assertThat(todo.getCancelReason()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = TodoStatus.class, names = "CANCELLED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("CANCELLED 以外へ移ると理由は NULL に戻る")
    void changeStatus_CANCELLED以外へ移る_理由はNULL(TodoStatus next) {
        TodoEntity todo = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_ARCHIVED);

        todo.changeStatus(next, USER_ID);

        assertThat(todo.getStatus()).isEqualTo(next);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("changeStatusWithLabel で CANCELLED 以外へ移ると理由は NULL に戻る")
    void changeStatusWithLabel_OPENへ移る_理由はNULL() {
        TodoEntity todo = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_UNASSIGNED);

        todo.changeStatusWithLabel(TodoStatus.OPEN, 3L, USER_ID);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("complete で COMPLETED になると理由は NULL に戻る")
    void complete_システム取消済み_理由はNULL() {
        TodoEntity todo = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_UNASSIGNED);

        todo.complete(USER_ID);

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.COMPLETED);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("reopenAfterShiftUnarchived: SHIFT_ARCHIVED の CANCELLED は OPEN に戻り、理由は NULL になる")
    void reopenAfterShiftUnarchived_アーカイブの取消_OPENに戻り理由はNULL() {
        TodoEntity todo = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_ARCHIVED);

        todo.reopenAfterShiftUnarchived();

        assertThat(todo.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(todo.getCancelReason()).isNull();
    }

    @Test
    @DisplayName("reopenAfterShiftUnarchived: 割当解除の取消（SHIFT_UNASSIGNED）・本人の取消（理由 NULL）は戻せない")
    void reopenAfterShiftUnarchived_別理由と本人の取消は拒否() {
        TodoEntity unassigned = todo(TodoStatus.CANCELLED, TodoCancelReason.SHIFT_UNASSIGNED);
        TodoEntity byUser = todo(TodoStatus.CANCELLED, null);

        org.assertj.core.api.Assertions.assertThatThrownBy(unassigned::reopenAfterShiftUnarchived)
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(byUser::reopenAfterShiftUnarchived)
                .isInstanceOf(IllegalStateException.class);
        assertThat(unassigned.getStatus()).isEqualTo(TodoStatus.CANCELLED);
        assertThat(unassigned.getCancelReason()).isEqualTo(TodoCancelReason.SHIFT_UNASSIGNED);
        assertThat(byUser.getStatus()).isEqualTo(TodoStatus.CANCELLED);
    }

    @ParameterizedTest
    @EnumSource(value = TodoStatus.class, names = "CANCELLED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("reopenAfterShiftUnarchived: CANCELLED 以外（未取消・完了済み）は戻す対象でないので拒否する")
    void reopenAfterShiftUnarchived_CANCELLED以外は拒否(TodoStatus status) {
        TodoEntity todo = todo(status, null);

        org.assertj.core.api.Assertions.assertThatThrownBy(todo::reopenAfterShiftUnarchived)
                .isInstanceOf(IllegalStateException.class);
        assertThat(todo.getStatus()).isEqualTo(status);
    }

    @Test
    @DisplayName("システム取消でラベルは外れ、再開後も外れたまま（取消前のラベルが OPEN に残って食い違わない・CMP-261227-0056 AC-16）")
    void システム取消と再開_ラベルは外れる() {
        TodoEntity archived = todo(TodoStatus.IN_PROGRESS, null).toBuilder().statusLabelId(3L).build();
        archived.cancelBySystem(TodoCancelReason.SHIFT_ARCHIVED);
        assertThat(archived.getStatusLabelId()).as("取り消し済みに独自ラベルを残さない").isNull();
        archived.reopenAfterShiftUnarchived();
        assertThat(archived.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(archived.getStatusLabelId()).isNull();

        TodoEntity unassigned = todo(TodoStatus.IN_PROGRESS, null).toBuilder().statusLabelId(3L).build();
        unassigned.cancelBySystem(TodoCancelReason.SHIFT_UNASSIGNED);
        unassigned.reopenAfterReassigned();
        assertThat(unassigned.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(unassigned.getStatusLabelId()).isNull();
    }

    private static TodoEntity todo(TodoStatus status, TodoCancelReason reason) {
        return TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(USER_ID)
                .title("1211 取消理由")
                .status(status)
                .cancelReason(reason)
                .priority(TodoPriority.MEDIUM)
                .createdBy(USER_ID)
                .sortOrder(0)
                .build();
    }
}
