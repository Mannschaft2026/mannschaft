package com.mannschaft.app.schedule.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.config.OrgScopeId;
import com.mannschaft.app.schedule.dto.AttendanceResponse;
import com.mannschaft.app.schedule.dto.AttendanceTeamBreakdownResponse;
import com.mannschaft.app.schedule.CalendarSyncScopeType;
import com.mannschaft.app.schedule.dto.CreateScheduleRequest;
import com.mannschaft.app.schedule.dto.ScheduleDetailResponse;
import com.mannschaft.app.schedule.dto.ScheduleResponse;
import com.mannschaft.app.schedule.dto.UpdateScheduleRequest;
import com.mannschaft.app.schedule.service.ScheduleAttendanceService;
import com.mannschaft.app.schedule.service.ScheduleReminderService;
import com.mannschaft.app.schedule.service.ScheduleScheduledTaskService;
import com.mannschaft.app.schedule.service.ScheduleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 組織スケジュールコントローラー。組織スコープのスケジュールCRUD・出欠管理APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/organizations/{orgPublicId}/schedules")
@Tag(name = "組織スケジュール管理", description = "F03.1 組織スコープのスケジュール・出欠管理")
@RequiredArgsConstructor
public class OrgScheduleController {

    private static final String SCOPE_TYPE_ORGANIZATION = "ORGANIZATION";

    private final ScheduleService scheduleService;
    private final ScheduleAttendanceService attendanceService;
    private final ScheduleReminderService reminderService;
    private final ScheduleScheduledTaskService scheduledTaskService;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final com.mannschaft.app.common.activityschedule.ActivityScheduleFacade activitySchedules;


    /**
     * 組織スケジュール一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "組織スケジュール一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ScheduleResponse>>> listSchedules(
            @PathVariable OrgScopeId orgPublicId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) String eventType,
            @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) String cursor) {
        Long orgId = orgPublicId.value();
        List<ScheduleResponse> schedules = scheduleService.listOrgSchedules(
                orgId, from, to, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(schedules));
    }

    /**
     * 組織スケジュールを作成する。
     */
    @PostMapping
    @Operation(summary = "組織スケジュール作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ScheduleResponse>> createSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @Valid @RequestBody CreateScheduleRequest request) {
        Long orgId = orgPublicId.value();
        ScheduleResponse response = scheduleService.createSchedule(
                request, orgId, SCOPE_TYPE_ORGANIZATION, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 組織スケジュール詳細を取得する。
     */
    @GetMapping("/{scheduleId}")
    @Operation(summary = "組織スケジュール詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ScheduleDetailResponse>> getSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        Long orgId = orgPublicId.value();
        var entity = scheduleService.getScheduleWithAccessCheck(scheduleId, SecurityUtils.getCurrentUserId());
        String createdByDisplayName = nameResolverService.resolveUserDisplayName(entity.getCreatedBy());
        String scopeName = nameResolverService.resolveScopeName(SCOPE_TYPE_ORGANIZATION, orgId);
        String scopeIconUrl = nameResolverService.resolveIconUrl(SCOPE_TYPE_ORGANIZATION, orgId);
        String myAttendanceStatus = attendanceService
                .getMyAttendanceStatus(scheduleId, SecurityUtils.getCurrentUserId())
                .orElse(null);
        var targetResponse = scheduleService.targetResponseForViewer(
                entity, SecurityUtils.getCurrentUserId());
        ScheduleDetailResponse response = ScheduleDetailResponse.builder()
                .id(entity.getId())
                .createdBy(entity.getCreatedBy())
                .detail(new ScheduleDetailResponse.ScheduleDetailContentDto(
                        entity.getDescription(), entity.getVisibility().name(), entity.getColor(),
                        entity.getCommentOption() != null ? entity.getCommentOption().name() : null))
                .allowProxyAttendance(entity.getAllowProxyAttendance())
                .isProxyAutoAccept(entity.getIsProxyAutoAccept())
                .content(new ScheduleResponse.ScheduleContentDto(
                        entity.getTitle(),
                        entity.getStatus().name(),
                        entity.getEventType().name(),
                        entity.getLocation(),
                        entity.getAttendanceRequired()))
                .time(new ScheduleResponse.ScheduleTimeDto(
                        entity.getStartAt(), entity.getEndAt(), entity.getAllDay()))
                .scope(new ScheduleResponse.ScheduleScopeDto(scopeName, scopeIconUrl))
                .academic(new ScheduleResponse.ScheduleAcademicDto(
                        null,
                        entity.getAcademicYear() != null ? entity.getAcademicYear().intValue() : null,
                        entity.getSourceScheduleId()))
                .audit(new ScheduleResponse.ScheduleAuditDto(entity.getCreatedAt(), createdByDisplayName))
                .recurrenceInfo(new ScheduleResponse.ScheduleRecurrenceDto(
                        entity.getRecurrenceRule(), entity.getParentScheduleId(), entity.getIsException()))
                .myAttendanceStatus(myAttendanceStatus)
                .targetMode(targetResponse.targetMode())
                .targetCount(targetResponse.targetCount())
                .targets(targetResponse.targets())
                .reminders(reminderService.getReminders(scheduleId))
                .scheduledTasks(scheduledTaskService.findTaskResponsesForSchedule(scheduleId))
                .build();
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 組織スケジュールの予約タスク（予約アンケート / 予約出欠募集）を取り消す（機能55 第三陣）。
     *
     * <p>PENDING（作成待ち）のタスクのみ取消可能。既に materialize 済み等は 409。</p>
     */
    @DeleteMapping("/{scheduleId}/scheduled-tasks/{taskId}")
    @Operation(summary = "予約タスク取消")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "取消成功")
    public ResponseEntity<Void> cancelScheduledTask(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId,
            @PathVariable UUID taskId) {
        Long orgId = orgPublicId.value();
        // 認可: 当該予定が閲覧可能か（CanView）を確認してから取消する（既存の予定操作と同等基準）
        scheduleService.getScheduleWithAccessCheck(scheduleId, SecurityUtils.getCurrentUserId());
        scheduledTaskService.cancelTask(taskId, CalendarSyncScopeType.ORGANIZATION, orgId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 組織スケジュールを更新する。
     */
    @PatchMapping("/{scheduleId}")
    @Operation(summary = "組織スケジュール更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ScheduleResponse>> updateSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId,
            @Valid @RequestBody UpdateScheduleRequest request,
            @RequestParam(defaultValue = "THIS_ONLY") String updateScope) {
        ScheduleResponse response = activitySchedules.update(
                scheduleId, "ORGANIZATION", orgPublicId.value(), SecurityUtils.getCurrentUserId(), request, updateScope);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    @GetMapping("/{scheduleId}/activities")
    @Operation(summary = "予定に関連する閲覧可能な活動記録")
    public ResponseEntity<ApiResponse<List<com.mannschaft.app.activity.dto.ActivityRecordResponse>>> linkedActivities(
            @PathVariable OrgScopeId orgPublicId, @PathVariable Long scheduleId) {
        return ResponseEntity.ok(ApiResponse.of(activitySchedules.linked(scheduleId, "ORGANIZATION", orgPublicId.value(), SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/{scheduleId}/activity-sync-preview")
    @Operation(summary = "予定編集時の活動記録同期確認")
    public ResponseEntity<ApiResponse<com.mannschaft.app.activity.dto.ActivitySyncPreviewResponse>> activitySyncPreview(
            @PathVariable OrgScopeId orgPublicId, @PathVariable Long scheduleId,
            @Valid @RequestBody com.mannschaft.app.activity.dto.ActivitySyncPreviewRequest request) {
        return ResponseEntity.ok(ApiResponse.of(activitySchedules.preview(scheduleId, "ORGANIZATION", orgPublicId.value(), SecurityUtils.getCurrentUserId(), request)));
    }

    /**
     * 組織スケジュールを削除する（論理削除）。
     */
    @DeleteMapping("/{scheduleId}")
    @Operation(summary = "組織スケジュール削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId,
            @RequestParam(defaultValue = "THIS_ONLY") String updateScope) {
        scheduleService.deleteSchedule(scheduleId, updateScope, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 組織スケジュールをキャンセルする。
     */
    @PostMapping("/{scheduleId}/cancel")
    @Operation(summary = "組織スケジュールキャンセル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "キャンセル成功")
    public ResponseEntity<Void> cancelSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        scheduleService.cancelSchedule(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 組織スケジュールの出欠集計を取得する。
     *
     * <p><b>認可（認可根治 Wave3-B6）</b>: 個人名付き出欠一覧の漏洩を防ぐため、当該スケジュールが
     * 属する組織のメンバーのみ閲覧可（entity 由来 scope・{@code checkMembership} 水準）。</p>
     */
    @GetMapping("/{scheduleId}/attendances")
    @Operation(summary = "組織出欠集計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<AttendanceResponse>>> getAttendances(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        List<AttendanceResponse> responses =
                attendanceService.getAttendances(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * 組織スケジュールの出欠一覧をCSVエクスポートする。
     *
     * <p><b>認可（認可根治 Wave3-B6）</b>: getAttendances と同じく当該組織のメンバーのみ。</p>
     */
    @SupportAccessDenied
    @GetMapping("/{scheduleId}/attendances/export")
    @Operation(summary = "組織出欠CSVエクスポート")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "エクスポート成功")
    public ResponseEntity<byte[]> exportAttendancesCsv(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        String csv = attendanceService.exportAttendancesCsv(scheduleId, SecurityUtils.getCurrentUserId());
        byte[] csvBytes = csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=attendances_" + scheduleId + ".csv")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csvBytes);
    }

    /**
     * 組織スケジュールの出欠をチーム別内訳（by_team）で集計取得する
     * （(B) 組織→参加チーム配信 案C フェーズB・出欠のチーム別内訳）。
     *
     * <p>全体集計（{@code total}・実人数 DISTINCT）＋チーム別内訳（{@code by_team}・重複計上あり）を返す。
     * 作成時トグル {@code team_breakdown_enabled = TRUE} の組織スケジュールでのみ by_team を算出する。
     * トグル OFF（既定）は {@code by_team = null}（従来挙動＝全体集計のみ）。個別メンバーの出欠情報は含まない。</p>
     *
     * <p><b>認可</b>: チーム別内訳は組織の運用管理データのため、当該組織の ADMIN / DEPUTY_ADMIN のみ参照可能
     * （兄弟の組織管理 EP と同じ {@code checkAdminOrAbove} 正準パターン。F03.1 §6「組織レベルの出欠集計・
     * 個人名付き一覧は ADMIN のみ」に準拠）。非 ADMIN は 403（{@code COMMON_002}）。</p>
     */
    @GetMapping("/{scheduleId}/attendances/team-breakdown")
    @Operation(summary = "組織出欠チーム別内訳集計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<AttendanceTeamBreakdownResponse>> getAttendanceTeamBreakdown(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        Long orgId = orgPublicId.value();
        accessControlService.checkAdminOrAbove(
                SecurityUtils.getCurrentUserId(), orgId, SCOPE_TYPE_ORGANIZATION);
        scheduleService.checkOrganizationScheduleScope(orgId, scheduleId);
        AttendanceTeamBreakdownResponse response = attendanceService.getAttendanceTeamBreakdown(scheduleId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 組織スケジュールの出欠チーム別内訳をCSVエクスポートする
     * （F03.1: {@code チーム名,出席,一部参加,欠席,未回答,合計} ＋末尾「合計」行）。
     *
     * <p><b>認可</b>: 集計 EP と同じく当該組織の ADMIN / DEPUTY_ADMIN のみ。非 ADMIN は 403。</p>
     */
    @SupportAccessDenied
    @GetMapping("/{scheduleId}/attendances/team-breakdown/export")
    @Operation(summary = "組織出欠チーム別内訳CSVエクスポート")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "エクスポート成功")
    public ResponseEntity<byte[]> exportAttendanceTeamBreakdownCsv(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        Long orgId = orgPublicId.value();
        accessControlService.checkAdminOrAbove(
                SecurityUtils.getCurrentUserId(), orgId, SCOPE_TYPE_ORGANIZATION);
        scheduleService.checkOrganizationScheduleScope(orgId, scheduleId);
        String csv = attendanceService.exportAttendanceTeamBreakdownCsv(scheduleId);
        byte[] csvBytes = csv.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=org_attendance_team_breakdown_" + scheduleId + ".csv")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csvBytes);
    }

    /**
     * 組織スケジュールを複製する。
     *
     * <p><b>認可（認可根治 Wave3-B6・BOLA是正）</b>: {@code ScheduleService.duplicateSchedule} は
     * クロス招待受諾（{@code ScheduleCrossRefService.acceptInvitation}）からも呼ばれる共有メソッドで
     * 認可を持たないため、この public な複製 API 入口で複製元(source)の entity 由来 scope に対する
     * 予定管理権限を確認する（他 team/org の scheduleId を渡す複製元なりすましを防ぐ）。</p>
     */
    @PostMapping("/{scheduleId}/duplicate")
    @Operation(summary = "組織スケジュール複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<ScheduleResponse>> duplicateSchedule(
            @PathVariable OrgScopeId orgPublicId,
            @PathVariable Long scheduleId) {
        Long userId = SecurityUtils.getCurrentUserId();
        scheduleService.checkScheduleManagementAccess(scheduleId, userId);
        ScheduleResponse response = scheduleService.duplicateSchedule(scheduleId, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }
}
