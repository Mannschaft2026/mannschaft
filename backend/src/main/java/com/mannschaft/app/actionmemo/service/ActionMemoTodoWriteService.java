package com.mannschaft.app.actionmemo.service;

import com.mannschaft.app.actionmemo.ActionMemoErrorCode;
import com.mannschaft.app.actionmemo.dto.ActionMemoResponse;
import com.mannschaft.app.actionmemo.dto.ActionMemoTodoWriteScope;
import com.mannschaft.app.actionmemo.dto.CreateActionMemoRequest;
import com.mannschaft.app.actionmemo.dto.UpdateActionMemoRequest;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoService;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 行動メモが関連 TODO を書き換える場合に、業務トランザクションの外で親の世代を固定する。 */
@Service
@RequiredArgsConstructor
public class ActionMemoTodoWriteService {
    private final ActionMemoService memos;
    private final TodoService todos;
    private final TodoWriteLifecycleService lifecycle;

    public ActionMemoResponse createMemo(CreateActionMemoRequest request, Long userId) {
        if (request.getRelatedTodoId() != null && (request.isCompletesTodo() || request.getProgressRate() != null)) {
            request.setTodoWriteScope(readScope(request.getRelatedTodoId()));
        }
        return memos.createMemo(request, userId);
    }

    public ActionMemoResponse updateMemo(Long memoId, UpdateActionMemoRequest request, Long userId) {
        if (Boolean.TRUE.equals(request.getCompletesTodo()) || request.getProgressRate() != null) {
            Long todoId = request.getRelatedTodoId() != null ? request.getRelatedTodoId()
                    : memos.findOwnRelatedTodoId(memoId, userId);
            if (todoId != null) {
                request.setTodoWriteScope(readScope(todoId));
            }
        }
        return memos.updateMemo(memoId, request, userId);
    }

    private ActionMemoTodoWriteScope readScope(Long todoId) {
        return todos.findMutationScope(todoId)
                .map(actual -> {
                    TodoMutationScope scope = lifecycle.readGeneration(
                            actual.scopeType(), actual.scopeId(), ActionMemoErrorCode.ACTION_MEMO_TODO_NOT_FOUND);
                    // 親の状態で応答を変えるのは、業務サービスで既存の認可を済ませた後に限る。
                    return new ActionMemoTodoWriteScope(todoId, scope, lifecycle.isLiveScope(scope));
                }).orElse(null);
    }
}
