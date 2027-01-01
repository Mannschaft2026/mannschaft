package com.mannschaft.app.todo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.policy.TodoAccessPolicy;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.TodoStatusBucket;
import com.mannschaft.app.todo.TodoStatusLabelScope;
import com.mannschaft.app.todo.dto.BulkStatusChangeRequest;
import com.mannschaft.app.todo.dto.BulkStatusChangeResponse;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.entity.TodoStatusLabelEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TodoStatusServiceBulkChangeTest {

    @Mock private TodoRepository todoRepository;
    @Mock private ProjectRepository projectRepository;
    @Mock private ProjectService projectService;
    @Mock private NameResolverService nameResolverService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private TodoProgressService todoProgressService;
    @Mock private MilestoneGateService milestoneGateService;
    @Mock private TodoStatusLabelService todoStatusLabelService;
    @Mock private TodoService todoService;
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate gate;
    @Mock private TodoAssigneeRepository assigneeRepository;
    @Mock private TodoAccessGuard todoAccessGuard;
    @InjectMocks private TodoStatusService service;

    /** 一括変更の絞り込みは本物の窓口に任せる（所属の判定だけを差し替える）。 */
    @org.junit.jupiter.api.BeforeEach
    void setUpGuard() {
        org.mockito.Mockito.lenient().when(gate.isScopeRegularMemberOrAbove(100L, 10L, "TEAM")).thenReturn(true);
        TodoAccessGuard real = new TodoAccessGuard(todoRepository, assigneeRepository, null,
                new TodoAccessPolicy(gate, assigneeRepository), gate);
        when(todoAccessGuard.filterAuthorized(any(), any(), any(), any(), any())).thenAnswer(inv -> real.filterAuthorized(
                inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4)));
    }

    @Test
    void ロックなしは従来のdata配列と空のスキップ配列を返す() throws Exception {
        TodoEntity open = todo(1L, 10L, false);
        when(todoRepository.findByIdInAndDeletedAtIsNull(List.of(1L))).thenReturn(List.of(open));

        BulkStatusChangeResponse result = change(List.of(1L));

        assertThat(result.getData()).extracting("id").containsExactly(1L);
        assertThat(result.getSkippedLockedIds()).isEmpty();
        assertThat(open.getStatus()).isEqualTo(TodoStatus.IN_PROGRESS);
        assertThat(new ObjectMapper().valueToTree(result).path("data").isArray()).isTrue();
        assertThat(new ObjectMapper().valueToTree(result).path("skippedLockedIds").isArray()).isTrue();
        verify(todoRepository).save(open);
        verify(eventPublisher).publishEvent(org.mockito.ArgumentMatchers.any(
                com.mannschaft.app.todo.event.TodoStatusChangedEvent.class));
    }

    @Test
    void 混在時はロック済みのみスキップし越境と論理削除IDを漏らさない() {
        TodoEntity open = todo(1L, 10L, false);
        TodoEntity locked = todo(2L, 10L, true);
        TodoEntity foreign = todo(3L, 20L, true);
        // 論理削除 ID=4 は repository の DeletedAtIsNull 条件で返されない。
        List<Long> ids = List.of(1L, 2L, 3L, 4L);
        when(todoRepository.findByIdInAndDeletedAtIsNull(ids)).thenReturn(List.of(open, locked, foreign));

        BulkStatusChangeResponse result = change(ids);

        assertThat(result.getData()).extracting("id").containsExactly(1L);
        assertThat(result.getSkippedLockedIds()).containsExactly(2L);
        assertThat(locked.getStatus()).isEqualTo(TodoStatus.OPEN);
        assertThat(foreign.getStatus()).isEqualTo(TodoStatus.OPEN);
        verify(todoRepository, never()).save(locked);
        verify(todoRepository, never()).save(foreign);
        verifyNoInteractions(projectRepository, milestoneGateService, todoProgressService);
    }

    @Test
    void 全件ロック時は副作用なしで空のdataを返す() {
        TodoEntity locked = todo(2L, 10L, true);
        when(todoRepository.findByIdInAndDeletedAtIsNull(List.of(2L))).thenReturn(List.of(locked));

        BulkStatusChangeResponse result = change(List.of(2L));

        assertThat(result.getData()).isEmpty();
        assertThat(result.getSkippedLockedIds()).containsExactly(2L);
        assertThat(locked.getStatus()).isEqualTo(TodoStatus.OPEN);
        verify(todoRepository, never()).save(org.mockito.ArgumentMatchers.any());
        verifyNoInteractions(eventPublisher, projectRepository, milestoneGateService, todoProgressService);
    }

    @Test
    void 現ラベルのバケットが食い違うTODOだけラベルが外れ_ラベル取得は1回で済む() {
        TodoEntity mismatched = todo(1L, 10L, false).toBuilder().statusLabelId(51L).build();
        TodoEntity matched = todo(2L, 10L, false).toBuilder().statusLabelId(52L).build();
        TodoEntity mismatched2 = todo(3L, 10L, false).toBuilder().statusLabelId(51L).build();
        TodoEntity unlabeled = todo(4L, 10L, false);
        List<Long> ids = List.of(1L, 2L, 3L, 4L);
        when(todoRepository.findByIdInAndDeletedAtIsNull(ids))
                .thenReturn(List.of(mismatched, matched, mismatched2, unlabeled));
        org.mockito.Mockito.lenient().when(todoStatusLabelService.findActiveByIds(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of(label(51L, TodoStatusBucket.OPEN), label(52L, TodoStatusBucket.IN_PROGRESS)));

        change(ids);

        assertThat(mismatched.getStatusLabelId()).isNull();
        assertThat(mismatched2.getStatusLabelId()).isNull();
        assertThat(matched.getStatusLabelId()).isEqualTo(52L);
        assertThat(unlabeled.getStatusLabelId()).isNull();
        verify(todoStatusLabelService).findActiveByIds(java.util.Set.of(51L, 52L));
        org.mockito.Mockito.verifyNoMoreInteractions(todoStatusLabelService);
    }

    private static TodoStatusLabelEntity label(Long id, TodoStatusBucket bucket) {
        return TodoStatusLabelEntity.builder()
                .id(id).scopeType(TodoStatusLabelScope.TEAM).scopeId(10L)
                .name("独自" + id).bucket(bucket).build();
    }

    private BulkStatusChangeResponse change(List<Long> ids) {
        return service.bulkChangeStatus(TodoScopeType.TEAM, 10L,
                new BulkStatusChangeRequest(ids, "IN_PROGRESS")
                        .withMutationScope(new TodoMutationScope(TodoScopeType.TEAM, 10L, 0L)), 100L);
    }

    private TodoEntity todo(Long id, Long scopeId, boolean locked) {
        return TodoEntity.builder()
                .id(id).scopeType(TodoScopeType.TEAM).scopeId(scopeId)
                .status(TodoStatus.OPEN).milestoneLocked(locked).build();
    }
}
