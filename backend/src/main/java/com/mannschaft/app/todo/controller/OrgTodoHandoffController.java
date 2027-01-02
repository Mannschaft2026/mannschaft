package com.mannschaft.app.todo.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.TodoHandoffRequest;
import com.mannschaft.app.todo.dto.TodoHandoffResponse;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.security.TodoEntry;
import com.mannschaft.app.todo.service.TodoHandoffService;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 組織スコープ TODO キャッチボール API（F02.3.1 Phase 2）。
 */
@RestController
@RequestMapping("/api/v1/organizations/{orgId}/todos/{todoId}")
@Tag(name = "TODO キャッチボール（組織）", description = "F02.3.1 組織TODO の引き渡し操作と履歴取得")
@RequiredArgsConstructor
public class OrgTodoHandoffController {

    private final TodoHandoffService handoffService;
    private final TodoAccessGuard todoAccessGuard;
    private final TodoWriteLifecycleService writeLifecycleService;

    /**
     * 組織 TODO を別メンバーへ渡す。
     */
    @PostMapping("/handoff")
    @Operation(summary = "TODO キャッチボール（引き渡し）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "引き渡し成功（履歴行を新規作成）")
    public ResponseEntity<ApiResponse<TodoHandoffResponse>> handoff(
            @PathVariable Long orgId,
            @PathVariable Long todoId,
            @Valid @RequestBody TodoHandoffRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        todoAccessGuard.authorize(TodoAction.ASSIGN, todoId, TodoEntry.of(TodoScopeType.ORGANIZATION, orgId), actorId);
        writeLifecycleService.requireLiveScope(mutationScope, CommonErrorCode.COMMON_002);
        // 履歴行（todo_handoffs）を1行新規作成するため、リソース新規作成を表す 201 Created を返す
        return ResponseEntity.status(HttpStatus.CREATED).body(handoffService.handoff(
                TodoScopeType.ORGANIZATION, orgId, todoId, request.withMutationScope(mutationScope), actorId));
    }

    /**
     * 組織 TODO のキャッチボール履歴を取得する。
     */
    @GetMapping("/handoffs")
    @Operation(summary = "TODO キャッチボール履歴")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TodoHandoffResponse>>> listHistory(
            @PathVariable Long orgId,
            @PathVariable Long todoId) {
        return ResponseEntity.ok(handoffService.listHistory(
                TodoScopeType.ORGANIZATION, orgId, todoId, SecurityUtils.getCurrentUserId()));
    }
}
