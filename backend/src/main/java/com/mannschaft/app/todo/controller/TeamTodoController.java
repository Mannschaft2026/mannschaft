package com.mannschaft.app.todo.controller;

import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.dto.AddAssigneeRequest;
import com.mannschaft.app.todo.dto.AssigneeResponse;
import com.mannschaft.app.todo.dto.BulkStatusChangeRequest;
import com.mannschaft.app.todo.dto.BulkStatusChangeResponse;
import com.mannschaft.app.todo.dto.CommentResponse;
import com.mannschaft.app.todo.dto.CreateCommentRequest;
import com.mannschaft.app.todo.dto.CreateTodoRequest;
import com.mannschaft.app.todo.dto.GanttTodoResponse;
import com.mannschaft.app.todo.dto.LinkScheduleRequest;
import com.mannschaft.app.todo.dto.PersonalMemoRequest;
import com.mannschaft.app.todo.dto.PersonalMemoResponse;
import com.mannschaft.app.todo.dto.ProgressModeRequest;
import com.mannschaft.app.todo.dto.ProgressRateRequest;
import com.mannschaft.app.todo.dto.SharedMemoEntryRequest;
import com.mannschaft.app.todo.dto.SharedMemoEntryResponse;
import com.mannschaft.app.todo.dto.TodoResponse;
import com.mannschaft.app.todo.dto.TodoStatusChangeRequest;
import com.mannschaft.app.todo.dto.TodoStatusChangeResponse;
import com.mannschaft.app.todo.dto.UpdateCommentRequest;
import com.mannschaft.app.todo.dto.UpdateTodoRequest;
import com.mannschaft.app.todo.service.TodoAssigneeService;
import com.mannschaft.app.todo.service.TodoCommentService;
import com.mannschaft.app.todo.service.TodoGanttService;
import com.mannschaft.app.todo.service.TodoPersonalMemoService;
import com.mannschaft.app.todo.service.TodoScheduleLinkService;
import com.mannschaft.app.todo.service.TodoService;
import com.mannschaft.app.todo.service.TodoSharedMemoService;
import com.mannschaft.app.todo.service.TodoStatusService;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.team.service.TeamService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チームTODOコントローラー。チームスコープのTODO・担当者・コメントAPIを提供する。
 */
@RestController
@RequestMapping("/api/v1/teams/{teamId}/todos")
@Tag(name = "TODO（チーム）", description = "F02.3 チームTODO管理")
@RequiredArgsConstructor
public class TeamTodoController {

    private final TodoService todoService;
    private final TodoWriteLifecycleService writeLifecycleService;
    private final TodoStatusService todoStatusService;
    private final TodoAssigneeService todoAssigneeService;
    private final TodoCommentService commentService;
    private final TodoGanttService ganttService;
    private final TodoScheduleLinkService scheduleLinkService;
    private final TodoSharedMemoService sharedMemoService;
    private final TodoPersonalMemoService personalMemoService;
    private final TeamService teamService;
    private final TodoAccessGuard todoAccessGuard;


    /**
     * TODO一覧を取得する。
     *
     * @param sort ソート種別。"RECENT"（既定・作成新着順）または "PRIORITY"（優先度降順）。
     */
    @GetMapping
    @Operation(summary = "TODO一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<TodoResponse>> listTodos(
            @PathVariable String teamId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "RECENT") String sort) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 級 membership 検証（非メンバー 403）。
        todoAccessGuard.requireScopeMember(TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        // 認可（所属確認）の後に検証する。未定義値は 400 COMMON_001
        TodoStatus todoStatus = status != null ? EnumInputParser.parse(TodoStatus.class, status, "status") : null;
        return ResponseEntity.ok(todoService.listTodos(
                TodoScopeType.TEAM, internalTeamId, todoStatus, page, size, sort));
    }

    /**
     * TODOを作成する。
     */
    @PostMapping
    @Operation(summary = "TODO作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<TodoResponse>> createTodo(
            @PathVariable String teamId,
            @Valid @RequestBody CreateTodoRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, internalTeamId);
        // 認可根治（Wave5 todo硬化A）: scope 級 membership 検証（非メンバー 403）。
        todoAccessGuard.requireScopeMember(TodoScopeType.TEAM, internalTeamId, userId);
        writeLifecycleService.requireLiveScope(mutationScope, CommonErrorCode.COMMON_002);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(todoService.createTodo(TodoScopeType.TEAM, internalTeamId, request.withMutationScope(mutationScope), userId));
    }

    /**
     * TODO詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "TODO詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TodoResponse>> getTodo(
            @PathVariable String teamId,
            @PathVariable Long id) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(todoService.getTodo(id));
    }

    /**
     * チームTODOの直接の子TODO一覧を取得する。
     */
    @GetMapping("/{id}/children")
    @Operation(summary = "TODO子一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TodoResponse>>> getChildTodos(
            @PathVariable String teamId,
            @PathVariable Long id) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(todoService.getChildTodos(TodoScopeType.TEAM, internalTeamId, id));
    }

    /**
     * TODOを更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "TODO更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TodoResponse>> updateTodo(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody UpdateTodoRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, internalTeamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        writeLifecycleService.requireLiveScope(mutationScope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(todoService.updateTodo(id, request.withMutationScope(mutationScope)));
    }

    /**
     * TODOを削除する（論理削除）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "TODO削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteTodo(
            @PathVariable String teamId,
            @PathVariable Long id) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ 作成者 or ADMIN 検証（非該当 403）。
        todoAccessGuard.verifyScopeAndOwnerOrAdmin(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        todoService.deleteTodo(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 論理削除済みTODOを復元する。
     */
    @PostMapping("/{id}/restore")
    @Operation(summary = "TODO復元")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "復元成功")
    public ResponseEntity<ApiResponse<TodoResponse>> restoreTodo(
            @PathVariable String teamId,
            @PathVariable Long id) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ 作成者 or ADMIN 検証（非該当 403）。
        todoAccessGuard.verifyScopeAndOwnerOrAdmin(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        todoService.restoreTodo(id);
        return ResponseEntity.ok(todoService.getTodo(id));
    }

    /**
     * TODOステータスを変更する。
     */
    @PatchMapping("/{id}/status")
    @Operation(summary = "TODOステータス変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<ApiResponse<TodoStatusChangeResponse>> changeStatus(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody TodoStatusChangeRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, internalTeamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        writeLifecycleService.requireLiveScope(mutationScope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(todoStatusService.changeStatus(
                id, request.withMutationScope(mutationScope), SecurityUtils.getCurrentUserId()));
    }

    /**
     * TODO一括ステータス変更。
     */
    @PatchMapping("/bulk-status")
    @Operation(summary = "TODO一括ステータス変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<BulkStatusChangeResponse> bulkChangeStatus(
            @PathVariable String teamId,
            @Valid @RequestBody BulkStatusChangeRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, internalTeamId);
        // 認可根治（Wave5 todo硬化A）: scope 級 membership 検証（非メンバー 403）。
        // 越境 id 混入は Service 側の scope 絞りで対象外にする（BOLA 根治）。
        todoAccessGuard.requireScopeMember(TodoScopeType.TEAM, internalTeamId, userId);
        writeLifecycleService.requireLiveScope(mutationScope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(todoStatusService.bulkChangeStatus(
                TodoScopeType.TEAM, internalTeamId, request.withMutationScope(mutationScope), userId));
    }

    // --- 担当者 ---

    /**
     * 担当者を追加する。
     */
    @PostMapping("/{id}/assignees")
    @Operation(summary = "担当者追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<ApiResponse<AssigneeResponse>> addAssignee(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody AddAssigneeRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(todoAssigneeService.addAssignee(id, request, SecurityUtils.getCurrentUserId()));
    }

    /**
     * 担当者を削除する。
     */
    @DeleteMapping("/{id}/assignees/{userId}")
    @Operation(summary = "担当者削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> removeAssignee(
            @PathVariable String teamId,
            @PathVariable Long id,
            @PathVariable Long userId) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        todoAssigneeService.removeAssignee(id, userId);
        return ResponseEntity.noContent().build();
    }

    // --- コメント ---

    /**
     * コメント一覧を取得する。
     */
    @GetMapping("/{id}/comments")
    @Operation(summary = "コメント一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<CommentResponse>> listComments(
            @PathVariable String teamId,
            @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（早馬 BOLA 閉塞）: path scope 束縛＋membership 検証は Service で実施する。
        return ResponseEntity.ok(commentService.listComments(
                id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId(), page, size));
    }

    /**
     * コメントを追加する。
     */
    @PostMapping("/{id}/comments")
    @Operation(summary = "コメント追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<ApiResponse<CommentResponse>> addComment(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody CreateCommentRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(commentService.addComment(
                        id, TodoScopeType.TEAM, internalTeamId, request, SecurityUtils.getCurrentUserId()));
    }

    /**
     * コメントを編集する（本人のみ）。
     */
    @PutMapping("/{id}/comments/{commentId}")
    @Operation(summary = "コメント編集")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<CommentResponse>> updateComment(
            @PathVariable String teamId,
            @PathVariable Long id,
            @PathVariable Long commentId,
            @Valid @RequestBody UpdateCommentRequest request) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.ok(commentService.updateComment(
                id, TodoScopeType.TEAM, internalTeamId, commentId, request, SecurityUtils.getCurrentUserId()));
    }

    /**
     * コメントを削除する（本人またはADMIN）。
     */
    @DeleteMapping("/{id}/comments/{commentId}")
    @Operation(summary = "コメント削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteComment(
            @PathVariable String teamId,
            @PathVariable Long id,
            @PathVariable Long commentId) {
        commentService.deleteComment(id, commentId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // --- Phase 2: スケジュール連携 ---

    /**
     * 既存スケジュールとTODOを連携する。
     */
    @PostMapping("/{id}/link-schedule")
    @Operation(summary = "スケジュール連携")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "連携成功")
    public ResponseEntity<Void> linkSchedule(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody LinkScheduleRequest request) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        scheduleLinkService.linkScheduleToTodo(
                request.getScheduleId(), id, TodoScopeType.TEAM, internalTeamId,
                request.getParentId(), SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok().build();
    }

    /**
     * スケジュール連携を解除する。
     */
    @DeleteMapping("/{id}/link-schedule")
    @Operation(summary = "スケジュール連携解除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "解除成功")
    public ResponseEntity<Void> unlinkSchedule(
            @PathVariable String teamId,
            @PathVariable Long id) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        scheduleLinkService.unlinkScheduleFromTodo(
                id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // --- Phase 2: ガントバー ---

    /**
     * ガントバー用TODO一覧を取得する。
     * fromDate・toDate は必須（from > to の場合は400）。
     */
    @GetMapping("/gantt")
    @Operation(summary = "ガントバー用TODO一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<GanttTodoResponse>>> getGanttTodos(
            @PathVariable String teamId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Long internalTeamId = teamService.resolveTeamId(teamId);
        // 認可根治（Wave5 todo硬化A）: scope 級 membership 検証（非メンバー 403）。
        todoAccessGuard.requireScopeMember(TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        if (from.isAfter(to)) {
            return ResponseEntity.badRequest().build();
        }
        List<GanttTodoResponse> ganttTodos = ganttService.getGanttTodos(TodoScopeType.TEAM, internalTeamId, from, to);
        return ResponseEntity.ok(ApiResponse.of(ganttTodos));
    }

    // --- Phase 2: 進捗率管理 ---

    /**
     * 進捗率を手動設定する（手動モード必須）。
     */
    @PatchMapping("/{id}/progress")
    @Operation(summary = "進捗率更新（手動モード必須）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TodoResponse>> setProgressRate(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody ProgressRateRequest request) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        // setProgressRate は ActionMemoService からも呼ばれる共有メソッドのため、
        // ガードは共有メソッドではなく public 入口（本 Controller）で敷く。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId,
                SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(todoService.setProgressRate(id, request.getProgressRate()));
    }

    /**
     * 進捗モードを切り替える（手動 ↔ 自動）。
     */
    @PatchMapping("/{id}/progress-mode")
    @Operation(summary = "進捗モード切替（手動/自動）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<ApiResponse<TodoResponse>> setProgressMode(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody ProgressModeRequest request) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛（404 秘匿）＋ membership 検証（非メンバー 403）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        todoAccessGuard.verifyScopeAndMembership(id, TodoScopeType.TEAM, internalTeamId,
                SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(todoService.setProgressMode(id, request.getProgressManual()));
    }

    // --- Phase 2: 共有メモ ---

    /**
     * 共有メモ一覧を取得する（時系列昇順）。
     */
    @GetMapping("/{id}/memos")
    @Operation(summary = "共有メモ一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<SharedMemoEntryResponse>> listSharedMemos(
            @PathVariable String teamId,
            @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.ok(sharedMemoService.getSharedMemos(
                id, TodoScopeType.TEAM, internalTeamId, page, size, SecurityUtils.getCurrentUserId()));
    }

    /**
     * 共有メモを追加する。
     */
    @PostMapping("/{id}/memos")
    @Operation(summary = "共有メモ追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<ApiResponse<SharedMemoEntryResponse>> addSharedMemo(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody SharedMemoEntryRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(sharedMemoService.addSharedMemo(
                        id, TodoScopeType.TEAM, internalTeamId, currentUserId, request, currentUserId));
    }

    /**
     * 共有メモを編集する（投稿者のみ）。
     */
    @PutMapping("/{id}/memos/{memoId}")
    @Operation(summary = "共有メモ編集")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<SharedMemoEntryResponse>> updateSharedMemo(
            @PathVariable String teamId,
            @PathVariable Long id,
            @PathVariable Long memoId,
            @Valid @RequestBody SharedMemoEntryRequest request) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.ok(sharedMemoService.updateSharedMemo(
                id, TodoScopeType.TEAM, internalTeamId, memoId, SecurityUtils.getCurrentUserId(), request));
    }

    /**
     * 共有メモを論理削除する（投稿者またはADMIN）。
     */
    @DeleteMapping("/{id}/memos/{memoId}")
    @Operation(summary = "共有メモ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteSharedMemo(
            @PathVariable String teamId,
            @PathVariable Long id,
            @PathVariable Long memoId) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        sharedMemoService.deleteSharedMemo(
                id, TodoScopeType.TEAM, internalTeamId, memoId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // --- Phase 2: 個人メモ（チームTODO用） ---

    /**
     * 個人メモを取得する（本人のみ）。
     */
    @GetMapping("/{id}/my-memo")
    @Operation(summary = "個人メモ取得（チームTODO）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<PersonalMemoResponse>> getPersonalMemo(
            @PathVariable String teamId,
            @PathVariable Long id) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.ok(personalMemoService.getPersonalMemo(
                id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId()));
    }

    /**
     * 個人メモをUPSERTする（存在すれば更新、なければ作成）。
     */
    @PutMapping("/{id}/my-memo")
    @Operation(summary = "個人メモUPSERT（チームTODO）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "保存成功")
    public ResponseEntity<ApiResponse<PersonalMemoResponse>> upsertPersonalMemo(
            @PathVariable String teamId,
            @PathVariable Long id,
            @Valid @RequestBody PersonalMemoRequest request) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        return ResponseEntity.ok(personalMemoService.upsertPersonalMemo(
                id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId(), request));
    }

    /**
     * 個人メモを削除する（物理削除）。
     */
    @DeleteMapping("/{id}/my-memo")
    @Operation(summary = "個人メモ削除（チームTODO）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePersonalMemo(
            @PathVariable String teamId,
            @PathVariable Long id) {
        // 認可根治（Wave5 todo硬化B）: scope 束縛＋membership 検証は Service で実施する（署名拡張）。
        Long internalTeamId = teamService.resolveTeamId(teamId);
        personalMemoService.deletePersonalMemo(
                id, TodoScopeType.TEAM, internalTeamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
