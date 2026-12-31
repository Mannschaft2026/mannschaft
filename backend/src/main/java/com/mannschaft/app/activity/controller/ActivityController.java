package com.mannschaft.app.activity.controller;

import com.mannschaft.app.activity.ActivityMapper;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.dto.ActivityParticipantResponse;
import com.mannschaft.app.activity.dto.ActivityRecordResponse;
import com.mannschaft.app.activity.dto.AddParticipantsRequest;
import com.mannschaft.app.activity.dto.CreateActivityRequest;
import com.mannschaft.app.activity.dto.CreateDraftActivityRequest;
import com.mannschaft.app.activity.dto.DuplicateActivityRequest;
import com.mannschaft.app.activity.dto.RemoveParticipantsRequest;
import com.mannschaft.app.activity.dto.UpdateActivityRequest;
import com.mannschaft.app.activity.entity.ActivityResultEntity;
import com.mannschaft.app.activity.service.ActivityResultService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.EnumInputParser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 活動記録コントローラー。活動記録のCRUD・参加者管理APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/activities")
@Tag(name = "活動記録", description = "F06.4 活動記録CRUD・参加者管理")
@RequiredArgsConstructor
public class ActivityController {

    private final ActivityResultService activityService;
    private final ActivityMapper activityMapper;
    private final com.mannschaft.app.activity.service.ActivityDetailService activityDetails;
    private final com.mannschaft.app.activity.service.AutomaticActivityListService automaticActivityLists;
    private final com.mannschaft.app.common.activityschedule.ActivityScheduleFacade activitySchedules;
    private final com.mannschaft.app.common.activityschedule.ActivityMutationFacade activityMutations;
    private final com.mannschaft.app.common.activityschedule.ActivityScheduleCreationFacade activityCreation;
    /** 添付の検証（重複 400・他スコープ 403）。tx の外で先に当てる（CMP-261201-2347 A4-5、F06.4 §添付ファイルの検証）。 */
    private final com.mannschaft.app.activity.service.ActivityAttachmentService activityAttachments;


    /**
     * 活動記録一覧を取得する（オフセットページネーション）。
     *
     * <p><b>ページング方式</b>: {@code page}（0始まり・既定 0）と {@code limit} を受け取り
     * {@code PageRequest.of(page, limit)} に変換する単純なオフセットページングであり、
     * カーソルベースではない（旧 javadoc の「Cursor-based」という記述は誤りだった）。
     * {@code page} 未指定時は従来どおり 0 ページ目を返す（後方互換）。
     * {@code page} に負値、{@code limit} に 0 以下を渡すと {@code PageRequest.of} が
     * {@link IllegalArgumentException} を投げ、{@link com.mannschaft.app.common.GlobalExceptionHandler}
     * には専用ハンドラが無いため 500 に化けてしまう（本 PR が新たに `page` を追加したことで
     * 開けた口）。{@code @Min} 制約で 400 に倒す（Spring 6.1+ の組込みメソッド検証により
     * {@link org.springframework.web.method.annotation.HandlerMethodValidationException} が発火し、
     * {@code GlobalExceptionHandler#handleHandlerMethodValidation} が処理する）。</p>
     *
     * <p><b>本クラスに {@code @Validated} を付けてはならない</b>: 付けると Spring は
     * AOP プロキシ経由の従来型メソッドバリデーション（{@code ConstraintViolationException}）に
     * 切り替え、上記の組込み検証を抑止する。AOP 代理を作らない
     * {@code MockMvcBuilders.standaloneSetup(controller)} のような試験環境では
     * どちらの検証機構も働かなくなり、{@code @Min} 制約が素通りして 500 に戻ってしまう
     * （検分差し戻しで実際に踏んだ事故）。次に善意で {@code @Validated} を付け直さないこと。</p>
     *
     * <p>autoの元予定ACLをbulk判定し、活動ACLとの積をSQLのページ取得とCOUNTの同一述語へ適用する。
     * {@code data} 配列を維持し、{@code meta} に可視行だけの総件数とページ情報を追加する。
     * 一般読者のauto DRAFTは取得後にmetadataへ投影するが、行の後段除外は行わない。</p>
     */
    @GetMapping
    @Operation(summary = "活動記録一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<com.mannschaft.app.common.PagedResponse<ActivityRecordResponse>> listActivities(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @RequestParam(value = "template_id", required = false) Long templateId,
            @RequestParam(defaultValue = "20") @Min(1) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int page) {
        Page<ActivityRecordResponse> result = automaticActivityLists.list(
                SecurityUtils.getCurrentUserId(),
                EnumInputParser.parse(ActivityScopeType.class, scopeType, "scope_type"), scopeId, templateId, PageRequest.of(page, limit));
        return ResponseEntity.ok(com.mannschaft.app.common.PagedResponse.of(result.getContent(),
                new com.mannschaft.app.common.PagedResponse.PageMeta(result.getTotalElements(),
                        result.getNumber(), result.getSize(), result.getTotalPages())));
    }

    /**
     * 活動記録詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "活動記録詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<com.mannschaft.app.activity.dto.ActivityDetailResponse>> getActivity(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(activityDetails.getDetail(id, SecurityUtils.getCurrentUserId())));
    }

    /**
     * 活動記録を作成する。
     */
    @PostMapping
    @Operation(summary = "活動記録作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> createActivity(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @Valid @RequestBody CreateActivityRequest request) {
        ActivityScopeType scope = EnumInputParser.parse(ActivityScopeType.class, scopeType, "scope_type");
        activityAttachments.requireAttachableForCreate(scope, scopeId, request.getFileIds(), SecurityUtils.getCurrentUserId());
        ActivityRecordResponse response = activityCreation.create(
                scope, scopeId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /** 予定の内容と出席者を一度だけ複写して下書きを作成する。 */
    @PostMapping("/draft-from-schedule")
    @Operation(summary = "予定から活動記録の下書きを作成")
    public ResponseEntity<ApiResponse<com.mannschaft.app.activity.dto.ActivityDetailResponse>> draftFromSchedule(
            @RequestParam("scope_type") String scopeType, @RequestParam("scope_id") Long scopeId,
            @Valid @RequestBody com.mannschaft.app.activity.dto.CreateDraftFromScheduleRequest request) {
        return ResponseEntity.ok(ApiResponse.of(activityCreation.draft(request.scheduleId(), scopeType, scopeId,
                SecurityUtils.getCurrentUserId())));
    }

    /**
     * 下書き（DRAFT）活動記録を作成する（F06.4 下書き対応）。
     *
     * <p>AC-8: title + activityDate のみの最小項目で作成可能。DRAFT は作成者のみ閲覧可。</p>
     */
    @PostMapping("/draft")
    @Operation(summary = "活動記録 下書き作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> createDraftActivity(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @Valid @RequestBody CreateDraftActivityRequest request) {
        ActivityResultEntity response = activityService.createDraftActivity(
                SecurityUtils.getCurrentUserId(), EnumInputParser.parse(ActivityScopeType.class, scopeType, "scope_type"), scopeId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(activityMapper.toActivityRecordResponse(response)));
    }

    /**
     * 下書き活動記録を公開する（DRAFT → PUBLISHED）。
     *
     * <p>AC-9: 既に PUBLISHED のものを publish すると 400。</p>
     */
    @PostMapping("/{id}/publish")
    @Operation(summary = "活動記録 公開")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "公開成功")
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> publishActivity(@PathVariable Long id,
            @Valid @RequestBody(required = false) com.mannschaft.app.activity.dto.ActivityVersionRequest request) {
        return ResponseEntity.ok(ApiResponse.of(activityMutations.publish(id,
                SecurityUtils.getCurrentUserId(), request == null ? null : request.version())));
    }

    /** 既存Java呼び出し元との互換性を保つ。 */
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> publishActivity(Long id) {
        return publishActivity(id, null);
    }

    /**
     * 活動記録を更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "活動記録更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> updateActivity(
            @PathVariable Long id,
            @Valid @RequestBody UpdateActivityRequest request) {
        activityAttachments.requireAttachableForUpdate(id, request.getFileIds(), SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(activityMutations.update(id, SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 活動記録を削除する。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "活動記録削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteActivity(@PathVariable Long id) {
        activityMutations.delete(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 活動記録を複製する。
     */
    @PostMapping("/{id}/duplicate")
    @Operation(summary = "活動記録複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<ActivityRecordResponse>> duplicateActivity(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) DuplicateActivityRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(
                activityMutations.duplicate(id, SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 参加者を追加する。
     */
    @PostMapping("/{id}/participants")
    @Operation(summary = "参加者追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "追加成功")
    public ResponseEntity<ApiResponse<List<ActivityParticipantResponse>>> addParticipants(
            @PathVariable Long id,
            @Valid @RequestBody AddParticipantsRequest request) {
        return ResponseEntity.ok(ApiResponse.of(activityMutations.addParticipants(id, SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 参加者を削除する。
     */
    @DeleteMapping("/{id}/participants")
    @Operation(summary = "参加者削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "削除成功")
    public ResponseEntity<ApiResponse<List<ActivityParticipantResponse>>> removeParticipants(
            @PathVariable Long id,
            @Valid @RequestBody RemoveParticipantsRequest request) {
        return ResponseEntity.ok(ApiResponse.of(activityMutations.removeParticipants(id, SecurityUtils.getCurrentUserId(), request)));
    }
}
