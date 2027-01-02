package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.security.ViewableTodoScopes;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;

/**
 * 期限が近い・過ぎた担当 TODO の照会（統合インボックス用。CMP-261230-1248）。
 *
 * <p>担当の行は脱退しても残るので、いま見られるスコープの TODO だけを返す。インボックスが TODO の Repository へ
 * 直接届かないよう、Entity ではなく値で渡す。</p>
 */
@Service
@RequiredArgsConstructor
public class TodoDueQueryService {

    /** 空の IN リストを避けるための、実在しない ID。 */
    private static final Collection<Long> NO_SCOPE = List.of(-1L);

    private final TodoRepository todoRepository;
    private final TodoAssigneeRepository assigneeRepository;
    private final TodoAccessGuard todoAccessGuard;

    /** 期限の近い担当 TODO（判定用。題名・説明は持たない）。 */
    public record DueTodo(Long id, LocalDate dueDate, LocalTime dueTime, TodoScopeType scopeType, Long scopeId) {
    }

    /** 期限の近い担当 TODO の中身。 */
    public record DueTodoContent(Long id, String title, String description) {
    }

    /** 期限が {@code cutoff} 以前の未完了の担当 TODO を、期限の早い順に最大 {@code limit} 件返す。 */
    public List<DueTodo> findDueTodos(Long userId, LocalDate cutoff, int limit) {
        ViewableTodoScopes scopes = todoAccessGuard.findViewableAssignedScopes(userId);
        return todoRepository.findMyDueTodoRows(userId, cutoff, orNone(scopes.teamIds()),
                        orNone(scopes.organizationIds()), Limit.of(limit)).stream()
                .map(todo -> new DueTodo(todo.getId(), todo.getDueDate(), todo.getDueTime(), todo.getScopeType(),
                        todo.getScopeId()))
                .toList();
    }

    /** 指定した TODO のうち、いまも {@link #findDueTodos} の条件に合うものの中身（合わないものは含めない）。 */
    public List<DueTodoContent> findDueTodoContents(Long userId, LocalDate cutoff, Collection<Long> todoIds) {
        ViewableTodoScopes scopes = todoAccessGuard.findViewableAssignedScopes(userId);
        return todoRepository.findMyDueTodoContents(userId, cutoff, orNone(scopes.teamIds()),
                        orNone(scopes.organizationIds()), todoIds).stream()
                .map(todo -> new DueTodoContent(todo.getId(), todo.getTitle(), todo.getDescription()))
                .toList();
    }

    /** 期限のある未完了の TODO を担当していて、いま見られるか。 */
    public boolean isVisibleDueTodo(Long userId, Long todoId) {
        return assigneeRepository.existsByTodoIdAndUserId(todoId, userId)
                && todoRepository.findByIdAndDeletedAtIsNull(todoId).filter(TodoDueQueryService::isDue).isPresent()
                && todoAccessGuard.findAuthorized(TodoAction.VIEW, todoId, userId).isPresent();
    }

    private static boolean isDue(TodoEntity todo) {
        return todo.getDueDate() != null
                && (todo.getStatus() == TodoStatus.OPEN || todo.getStatus() == TodoStatus.IN_PROGRESS);
    }

    private static Collection<Long> orNone(Collection<Long> ids) {
        return ids.isEmpty() ? NO_SCOPE : ids;
    }
}
