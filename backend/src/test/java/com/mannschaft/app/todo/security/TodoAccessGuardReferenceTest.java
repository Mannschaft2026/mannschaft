package com.mannschaft.app.todo.security;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;

/** 親・プロジェクトに指定できるかの照合（CMP-261230-1248）。入口ごとの応答は TodoAccessPolicyMatrixIT が確かめる。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TodoAccessGuard の親・プロジェクトの照合")
class TodoAccessGuardReferenceTest {

    private static final Long TEAM_ID = 10L;
    private static final Long PROJECT_ID = 20L;
    private static final Long PARENT_ID = 30L;
    private static final Long TODO_ID = 40L;
    private static final Long CHILD_ID = 50L;

    @Mock private TodoRepository todoRepository;
    @Mock private ProjectRepository projectRepository;
    private TodoAccessGuard guard;

    @BeforeEach
    void setUp() {
        guard = new TodoAccessGuard(todoRepository, null, projectRepository, null, null);
    }

    private static TodoEntity todo(Long id, TodoScopeType type, Long scopeId, Long projectId, int depth) {
        return TodoEntity.builder().id(id).scopeType(type).scopeId(scopeId).projectId(projectId).depth(depth).build();
    }

    private void givenParent(TodoScopeType type, Long scopeId, Long projectId, int depth) {
        lenient().when(todoRepository.findByIdAndDeletedAtIsNull(PARENT_ID))
                .thenReturn(Optional.of(todo(PARENT_ID, type, scopeId, projectId, depth)));
    }

    /** 付け替える TODO の子孫。children 件の子と、その下に grandChildren 件。 */
    private void givenDescendants(List<Long> childIds, int grandChildren) {
        lenient().when(todoRepository.findByParentIdAndDeletedAtIsNullOrderByIdAsc(TODO_ID)).thenReturn(
                childIds.stream().map(id -> todo(id, TodoScopeType.TEAM, TEAM_ID, null, 1)).toList());
        lenient().when(todoRepository.countDescendants(TODO_ID)).thenReturn((long) childIds.size() + grandChildren);
    }

    private static void assertRejected(Runnable call, TodoErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(code);
    }

    private int attach(Long parentId) {
        return guard.requireParentFor(todo(TODO_ID, TodoScopeType.TEAM, TEAM_ID, null, 0), parentId);
    }

    @Test
    @DisplayName("親: 同じスコープ・同じプロジェクトなら、親の1つ下の階層を返す")
    void parentGivesDepth() {
        givenParent(TodoScopeType.TEAM, TEAM_ID, PROJECT_ID, 1);
        assertThat(guard.requireParent(TodoScopeType.TEAM, TEAM_ID, PROJECT_ID, PARENT_ID)).isEqualTo(2);
    }

    @Test
    @DisplayName("親: 不存在・別のチーム・番号が同じ別種のスコープを、同じ TODO_010 で断る")
    void parentOutsideScopeLooksMissing() {
        Stream.<Runnable>of(
                () -> lenient().when(todoRepository.findByIdAndDeletedAtIsNull(PARENT_ID)).thenReturn(Optional.empty()),
                () -> givenParent(TodoScopeType.TEAM, TEAM_ID + 1, null, 0),
                () -> givenParent(TodoScopeType.ORGANIZATION, TEAM_ID, null, 0)).forEach(given -> {
            given.run();
            assertRejected(() -> guard.requireParent(TodoScopeType.TEAM, TEAM_ID, null, PARENT_ID),
                    TodoErrorCode.TODO_NOT_FOUND);
            assertRejected(() -> attach(PARENT_ID), TodoErrorCode.TODO_NOT_FOUND);
        });
    }

    @Test
    @DisplayName("親: 別のプロジェクト・階層の上限・子の件数の上限を断る")
    void parentLimits() {
        givenParent(TodoScopeType.TEAM, TEAM_ID, PROJECT_ID, 0);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.SCOPE_MISMATCH);
        givenParent(TodoScopeType.TEAM, TEAM_ID, null, 2);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.MAX_DEPTH_EXCEEDED);
        givenParent(TodoScopeType.TEAM, TEAM_ID, null, 0);
        lenient().when(todoRepository.countByParentIdAndDeletedAtIsNull(PARENT_ID)).thenReturn(50L);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.CHILD_LIMIT_EXCEEDED);
    }

    @Test
    @DisplayName("付け替え: 子ごと動かして3階層に収まれば通し、超えれば断る")
    void attachCountsDescendants() {
        givenParent(TodoScopeType.TEAM, TEAM_ID, null, 0);
        givenDescendants(List.of(CHILD_ID), 0);
        assertThat(attach(PARENT_ID)).isEqualTo(1);
        givenDescendants(List.of(CHILD_ID), 1);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.MAX_DEPTH_EXCEEDED);
        givenDescendants(List.of(CHILD_ID), 0);
        givenParent(TodoScopeType.TEAM, TEAM_ID, null, 1);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.MAX_DEPTH_EXCEEDED);
    }

    @Test
    @DisplayName("付け替え: 自分自身・自分の子を親にできない（階層の値が古くても循環させない）")
    void attachRejectsCycles() {
        lenient().when(todoRepository.findByIdAndDeletedAtIsNull(TODO_ID))
                .thenReturn(Optional.of(todo(TODO_ID, TodoScopeType.TEAM, TEAM_ID, null, 0)));
        assertRejected(() -> attach(TODO_ID), TodoErrorCode.MAX_DEPTH_EXCEEDED);
        givenDescendants(List.of(PARENT_ID), 0);
        givenParent(TodoScopeType.TEAM, TEAM_ID, null, 0);
        assertRejected(() -> attach(PARENT_ID), TodoErrorCode.MAX_DEPTH_EXCEEDED);
    }

    @Test
    @DisplayName("プロジェクト: 同じスコープなら通し、不存在・別スコープを同じ TODO_001 で断る")
    void projectOutsideScopeLooksMissing() {
        ProjectEntity project = ProjectEntity.builder().scopeType(TodoScopeType.TEAM).scopeId(TEAM_ID).build();
        lenient().when(projectRepository.findByIdAndDeletedAtIsNull(PROJECT_ID)).thenReturn(Optional.of(project));
        assertThatCode(() -> guard.requireProject(TodoScopeType.TEAM, TEAM_ID, PROJECT_ID)).doesNotThrowAnyException();
        assertRejected(() -> guard.requireProject(TodoScopeType.TEAM, TEAM_ID + 1, PROJECT_ID),
                TodoErrorCode.PROJECT_NOT_FOUND);
        assertRejected(() -> guard.requireProject(TodoScopeType.PERSONAL, TEAM_ID, PROJECT_ID),
                TodoErrorCode.PROJECT_NOT_FOUND);
        assertRejected(() -> guard.requireProject(TodoScopeType.TEAM, TEAM_ID, PROJECT_ID + 1),
                TodoErrorCode.PROJECT_NOT_FOUND);
    }
}
