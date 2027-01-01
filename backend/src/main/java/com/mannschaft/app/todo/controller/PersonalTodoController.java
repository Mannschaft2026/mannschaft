package com.mannschaft.app.todo.controller;

import com.mannschaft.app.todo.security.AuthorizedTodo;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.security.TodoEntry;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.CreateTodoRequest;
import com.mannschaft.app.todo.dto.CalendarTodoResponse;
import com.mannschaft.app.todo.dto.GanttTodoResponse;
import com.mannschaft.app.todo.dto.LinkScheduleRequest;
import com.mannschaft.app.todo.dto.PatchTodoRequest;
import com.mannschaft.app.todo.dto.UpdateTodoRequest;
import com.mannschaft.app.todo.dto.PersonalMemoRequest;
import com.mannschaft.app.todo.dto.PersonalMemoResponse;
import com.mannschaft.app.todo.dto.ProgressModeRequest;
import com.mannschaft.app.todo.dto.ProgressRateRequest;
import com.mannschaft.app.todo.dto.TodoResponse;
import com.mannschaft.app.todo.dto.TodoStatusChangeRequest;
import com.mannschaft.app.todo.dto.TodoStatusChangeResponse;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.service.TodoGanttService;
import com.mannschaft.app.todo.service.TodoCalendarService;
import com.mannschaft.app.todo.service.TodoPersonalMemoService;
import com.mannschaft.app.todo.service.TodoScheduleLinkService;
import com.mannschaft.app.todo.service.TodoService;
import com.mannschaft.app.todo.service.TodoStatusService;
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
import java.util.ArrayList;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * 個人TODOコントローラー。全スコープ横断の自分のTODO一覧を提供する。
 *
 * <p><b>認可の所在</b>（正本: {@code docs/security/todo_access_policy_design.md}）:</p>
 * <ul>
 *   <li><b>TODO ID を受け取る EP</b>: 操作の名前だけを {@link TodoAccessGuard} へ<b>入口で</b>渡す。
 *       個人の TODO は持ち主（{@code scope_id}）、チーム・組織の TODO は所属中の担当者だけが通る。
 *       削除・復元は個人の TODO に限る。許されなければ理由によらず 404（{@code TODO_010}）にまとめ、
 *       TODO ID の存在有無を漏らさない。ガードを共有 Service ではなく Controller に置くのは、
 *       同 Service を使うバッチ・他ドメイン連携を巻き添えにしないため。</li>
 *   <li><b>自分の TODO 一覧・カレンダー</b>: 担当している TODO のうち、いま見られるスコープのものだけを返す
 *       （脱退中・サポーターの間は出さない）。</li>
 *   <li><b>作成・ガント</b>: スコープは常に {@code SecurityUtils.getCurrentUserId()} で確定した認証主体の ID で、
 *       リクエストからは指定できない。作成時に指定されたプロジェクト・親TODO・マイルストーンは
 *       {@code TodoService#createTodo} が「自分の個人スコープに属すること」を照合する。</li>
 * </ul>
 *
 * <p>入口と操作の対応は番人 {@code TodoEntryPointAuthorizationGuardTest}、実際の応答は
 * {@code TodoAccessPolicyMatrixIT} が固定する。</p>
 */
@RestController
@RequestMapping("/api/v1/todos")
@Tag(name = "TODO（個人）", description = "F02.3 個人TODO管理")
@RequiredArgsConstructor
public class PersonalTodoController {

    private final TodoService todoService;
    private final TodoWriteLifecycleService writeLifecycleService;
    private final TodoStatusService todoStatusService;
    private final TodoGanttService ganttService;
    private final TodoCalendarService calendarService;
    private final TodoScheduleLinkService scheduleLinkService;
    private final TodoPersonalMemoService personalMemoService;
    private final TodoAccessGuard todoAccessGuard;


    /**
     * 個人TODOを作成する。
     */
    // 認可の所在: スコープは呼び出し者自身の個人スコープに固定する（窓口の CREATE）。担当者・プロジェクト・親TODO・
    // マイルストーンの照合は TodoService#createTodo が行う（他人を担当者に入れる要求は 400）。
    @PostMapping
    @Operation(summary = "個人TODO作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<TodoResponse>> createPersonalTodo(
            @Valid @RequestBody CreateTodoRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorizeScope(TodoAction.CREATE, TodoScopeType.PERSONAL, userId, userId);
        // 個人TODOは作成者を担当者として自動追加（findMyTodosはassignee経由で取得するため）
        List<Long> assigneeIds = new ArrayList<>();
        if (request.getAssigneeIds() != null) {
            assigneeIds.addAll(request.getAssigneeIds());
        }
        if (!assigneeIds.contains(userId)) {
            assigneeIds.add(userId);
        }
        CreateTodoRequest enriched = new CreateTodoRequest(
                request.getTitle(), request.getDescription(), request.getProjectId(),
                request.getMilestoneId(), request.getPriority(), request.getDueDate(),
                request.getDueTime(), request.getSortOrder(), assigneeIds,
                request.getParentId(),
                request.getStartDate(), request.getLinkedScheduleId(),
                request.getProgressRate(), request.getCreateLinkedSchedule());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(todoService.createTodo(TodoScopeType.PERSONAL, userId, enriched.withMutationScope(new TodoMutationScope(TodoScopeType.PERSONAL, userId, 0L)), userId));
    }

    /**
     * 個人TODO詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "個人TODO詳細取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TodoResponse>> getPersonalTodo(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.VIEW, id, TodoEntry.personal(), userId);
        return ResponseEntity.ok(todoService.getTodo(id));
    }

    /**
     * 個人TODOステータスを変更する。
     */
    @PatchMapping("/{id}/status")
    @Operation(summary = "個人TODO ステータス変更")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<ApiResponse<TodoStatusChangeResponse>> changeStatus(
            @PathVariable Long id,
            @Valid @RequestBody TodoStatusChangeRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope mutationScope = authorizeScopedStatusMutation(id, userId);
        return ResponseEntity.ok(todoStatusService.changeStatus(id, request.withMutationScope(mutationScope), userId));
    }

    /**
     * ダッシュボードウィジェット用: TODO を完了/未完了トグル。
     * completed=true → COMPLETED、false → OPEN に切り替える。
     */
    @PatchMapping("/{id}/toggle")
    @Operation(summary = "個人TODO 完了トグル（ダッシュボード用）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "変更成功")
    public ResponseEntity<ApiResponse<TodoStatusChangeResponse>> toggleTodo(
            @PathVariable Long id,
            @RequestBody ToggleTodoRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope mutationScope = authorizeScopedStatusMutation(id, userId);
        String newStatus = request.completed() ? "COMPLETED" : "OPEN";
        return ResponseEntity.ok(todoStatusService.changeStatus(id, new TodoStatusChangeRequest(newStatus).withMutationScope(mutationScope), userId));
    }

    private TodoMutationScope authorizeScopedStatusMutation(Long todoId, Long userId) {
        TodoMutationScope actualScope = todoService.resolveMutationScope(todoId);
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(
                actualScope.scopeType(), actualScope.scopeId(), TodoErrorCode.TODO_NOT_FOUND);
        todoAccessGuard.authorize(TodoAction.PROGRESS, todoId, TodoEntry.personal(), userId);
        writeLifecycleService.requireLiveScope(mutationScope, TodoErrorCode.TODO_NOT_FOUND);
        return mutationScope;
    }

    record ToggleTodoRequest(boolean completed) {}

    /**
     * 個人TODOを更新する（タイトル・説明・優先度・開始日・期限）。
     */
    @PutMapping("/{id}")
    @Operation(summary = "個人TODO更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TodoResponse>> updatePersonalTodo(
            @PathVariable Long id,
            @Valid @RequestBody UpdateTodoRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope actualScope = todoService.resolveMutationScope(id);
        TodoMutationScope mutationScope = writeLifecycleService.readGeneration(
                actualScope.scopeType(), actualScope.scopeId(), TodoErrorCode.TODO_NOT_FOUND);
        todoAccessGuard.authorize(TodoAction.EDIT, id, TodoEntry.personal(), userId);
        writeLifecycleService.requireLiveScope(mutationScope, TodoErrorCode.TODO_NOT_FOUND);
        return ResponseEntity.ok(todoService.updateTodo(id, request.withMutationScope(mutationScope)));
    }

    /**
     * 個人TODOを削除する（論理削除）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "個人TODO削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePersonalTodo(@PathVariable Long id) {
        // チーム・組織の TODO は、作成者・担当者本人でも個人の入口からは消せない（窓口が 404 で断る）。
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.DELETE, id, TodoEntry.personal(), userId);
        todoService.deleteTodo(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 論理削除済みの個人TODOを復元する。
     */
    @PostMapping("/{id}/restore")
    @Operation(summary = "個人TODO復元")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "復元成功")
    public ResponseEntity<ApiResponse<TodoResponse>> restorePersonalTodo(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.RESTORE, id, TodoEntry.personal(), userId);
        todoService.restoreTodo(id);
        return ResponseEntity.ok(todoService.getTodo(id));
    }

    /**
     * 個人TODOを部分更新する（dueDate等）。
     */
    @PatchMapping("/{id}")
    @Operation(summary = "個人TODO部分更新（PATCH）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TodoResponse>> patchTodo(
            @PathVariable Long id,
            @Valid @RequestBody PatchTodoRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.EDIT, id, TodoEntry.personal(), userId);
        return ResponseEntity.ok(todoService.patchTodo(id, userId, request));
    }

    /**
     * 自分に割り当てられた全TODOを取得する（全スコープ横断）。
     */
    @SelfScopedEndpoint("対象は SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（getMyTodos メソッド本体）")
    @GetMapping("/my")
    @Operation(summary = "自分のTODO一覧（全スコープ横断）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TodoResponse>>> getMyTodos() {
        return ResponseEntity.ok(todoService.getMyTodos(SecurityUtils.getCurrentUserId()));
    }

    /**
     * ダッシュボード・マイカレンダー用に、自分が担当する全スコープの未完了 TODO を返す。
     */
    @SelfScopedEndpoint("TodoCalendarService#getMyCalendarTodos は SecurityUtils.getCurrentUserId() を検索条件に固定し、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い")
    @GetMapping("/my/calendar")
    @Operation(summary = "自分担当TODOのマイカレンダー表示用一覧（全スコープ横断）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<CalendarTodoResponse>>> getMyCalendarTodos(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (from.isAfter(to)) {
            return ResponseEntity.badRequest().build();
        }
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(calendarService.getMyCalendarTodos(userId, from, to)));
    }

    /**
     * 個人TODOの直接の子TODO一覧を取得する。
     */
    @GetMapping("/{id}/children")
    @Operation(summary = "個人TODO子一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TodoResponse>>> getChildTodos(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        AuthorizedTodo parent = todoAccessGuard.authorize(TodoAction.VIEW, id, TodoEntry.personal(), userId);
        return ResponseEntity.ok(todoService.getChildTodos(parent.scopeType(), parent.scopeId(), id));
    }

    // --- Phase 2: スケジュール連携 ---

    /**
     * 既存スケジュールと個人TODOを連携する。
     */
    @PostMapping("/{id}/link-schedule")
    @Operation(summary = "個人TODO スケジュール連携")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "連携成功")
    public ResponseEntity<Void> linkSchedule(
            @PathVariable Long id,
            @Valid @RequestBody LinkScheduleRequest request) {
        // 認可は Service が窓口（TodoAccessGuard）で行う。
        Long userId = SecurityUtils.getCurrentUserId();
        scheduleLinkService.linkScheduleToTodo(
                request.getScheduleId(), id, TodoScopeType.PERSONAL, userId, request.getParentId(), userId);
        return ResponseEntity.ok().build();
    }

    /**
     * 個人TODOのスケジュール連携を解除する。
     */
    @DeleteMapping("/{id}/link-schedule")
    @Operation(summary = "個人TODO スケジュール連携解除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "解除成功")
    public ResponseEntity<Void> unlinkSchedule(@PathVariable Long id) {
        // 認可は Service が窓口（TodoAccessGuard）で行う。
        Long userId = SecurityUtils.getCurrentUserId();
        scheduleLinkService.unlinkScheduleFromTodo(id, TodoScopeType.PERSONAL, userId, userId);
        return ResponseEntity.noContent().build();
    }

    // --- Phase 2: ガントバー ---

    /**
     * 個人ガントバー用TODO一覧を取得する。
     */
    @SelfScopedEndpoint("対象は SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（getGanttTodos メソッド本体）")
    @GetMapping("/gantt")
    @Operation(summary = "個人ガントバー用TODO一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<GanttTodoResponse>>> getGanttTodos(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (from.isAfter(to)) {
            return ResponseEntity.badRequest().build();
        }
        Long userId = SecurityUtils.getCurrentUserId();
        List<GanttTodoResponse> ganttTodos = ganttService.getGanttTodos(TodoScopeType.PERSONAL, userId, from, to);
        return ResponseEntity.ok(ApiResponse.of(ganttTodos));
    }

    // --- Phase 2: 進捗率管理 ---

    /**
     * 個人TODOの進捗率を手動設定する（手動モード必須）。
     */
    @PatchMapping("/{id}/progress")
    @Operation(summary = "個人TODO 進捗率更新（手動モード必須）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TodoResponse>> setProgressRate(
            @PathVariable Long id,
            @Valid @RequestBody ProgressRateRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.PROGRESS, id, TodoEntry.personal(), userId);
        return ResponseEntity.ok(todoService.setProgressRate(id, request.getProgressRate()));
    }

    /**
     * 個人TODOの進捗モードを切り替える（手動 ↔ 自動）。
     */
    @PatchMapping("/{id}/progress-mode")
    @Operation(summary = "個人TODO 進捗モード切替（手動/自動）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<ApiResponse<TodoResponse>> setProgressMode(
            @PathVariable Long id,
            @Valid @RequestBody ProgressModeRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        todoAccessGuard.authorize(TodoAction.EDIT, id, TodoEntry.personal(), userId);
        return ResponseEntity.ok(todoService.setProgressMode(id, request.getProgressManual()));
    }

    // --- Phase 2: 個人メモ ---

    /**
     * 個人メモを取得する（本人のみ）。
     */
    @GetMapping("/{id}/memo")
    @Operation(summary = "個人TODO 個人メモ取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<PersonalMemoResponse>> getPersonalMemo(@PathVariable Long id) {
        // 認可は Service が窓口（TodoAccessGuard）で行う。
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(personalMemoService.getPersonalMemo(
                id, TodoScopeType.PERSONAL, userId, userId));
    }

    /**
     * 個人メモをUPSERTする（存在すれば更新、なければ作成）。
     */
    @PutMapping("/{id}/memo")
    @Operation(summary = "個人TODO 個人メモUPSERT")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "保存成功")
    public ResponseEntity<ApiResponse<PersonalMemoResponse>> upsertPersonalMemo(
            @PathVariable Long id,
            @Valid @RequestBody PersonalMemoRequest request) {
        // 認可は Service が窓口（TodoAccessGuard）で行う。
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(personalMemoService.upsertPersonalMemo(
                id, TodoScopeType.PERSONAL, userId, userId, request));
    }

    /**
     * 個人メモを削除する（物理削除）。
     */
    @DeleteMapping("/{id}/memo")
    @Operation(summary = "個人TODO 個人メモ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePersonalMemo(@PathVariable Long id) {
        // 認可は Service が窓口（TodoAccessGuard）で行う。
        Long userId = SecurityUtils.getCurrentUserId();
        personalMemoService.deletePersonalMemo(id, TodoScopeType.PERSONAL, userId, userId);
        return ResponseEntity.noContent().build();
    }
}
