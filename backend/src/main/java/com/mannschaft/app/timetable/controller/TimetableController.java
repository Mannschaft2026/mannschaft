package com.mannschaft.app.timetable.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.timetable.TimetableVisibility;
import com.mannschaft.app.timetable.dto.CreateTimetableRequest;
import com.mannschaft.app.timetable.dto.DuplicateTimetableRequest;
import com.mannschaft.app.timetable.dto.TimetableResponse;
import com.mannschaft.app.timetable.dto.UpdateTimetableRequest;
import com.mannschaft.app.timetable.dto.WeeklyViewResponse;
import com.mannschaft.app.timetable.entity.TimetableEntity;
import com.mannschaft.app.timetable.service.TimetableService;
import com.mannschaft.app.timetable.service.TimetableTermScopeResolver;
import com.mannschaft.app.timetable.service.TimetableSlotService;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import com.mannschaft.app.common.SecurityUtils;

@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/timetables")
@Tag(name = "時間割管理", description = "F03.9 時間割のCRUD・ステータス遷移・複製")
@RequiredArgsConstructor
public class TimetableController {

    private final TimetableService timetableService;
    private final TimetableSlotService slotService;
    /** 所属組織 ID の解決はトランザクションの外（ここ）で行い、tx 本体へ渡す（D-3T）。 */
    private final TimetableTermScopeResolver termScopeResolver;

    @GetMapping
    @Operation(summary = "時間割一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TimetableResponse>>> listTimetables(
            @PathVariable Long teamId) {
        List<TimetableEntity> entities = timetableService.getByTeamId(teamId, SecurityUtils.getCurrentUserId());
        // 学期名は 1 クエリでまとめて引く（N+1 回避）
        Map<Long, String> termNames = timetableService.getTermNames(teamId, termScopeResolver.usableOrganizationIds(teamId),
                entities.stream().map(TimetableEntity::getTermId).toList());
        List<TimetableResponse> timetables = entities.stream()
                .map(e -> toResponse(e, termNames))
                .toList();
        return ResponseEntity.ok(ApiResponse.of(timetables));
    }

    @PostMapping
    @Operation(summary = "時間割作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> createTimetable(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateTimetableRequest request) {
        TimetableVisibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(TimetableVisibility.class, request.getVisibility(), "visibility")
                : TimetableVisibility.MEMBERS_ONLY;
        var data = new TimetableService.CreateTimetableData(
                request.getTermId(), request.getName(), visibility,
                request.getEffectiveFrom(), request.getEffectiveUntil(),
                request.getWeekPatternEnabled() != null ? request.getWeekPatternEnabled() : false,
                request.getWeekPatternBaseDate(), request.getPeriodOverride(),
                request.getNotes(), SecurityUtils.getCurrentUserId(),
                termScopeResolver.usableOrganizationIds(teamId));
        TimetableEntity entity = timetableService.create(teamId, data, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(toResponse(entity)));
    }

    @GetMapping("/current")
    @Operation(summary = "現在有効な時間割")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> getCurrentTimetable(
            @PathVariable Long teamId) {
        return timetableService.getEffective(teamId, LocalDate.now(), SecurityUtils.getCurrentUserId())
                .map(e -> ResponseEntity.ok(ApiResponse.of(toResponse(e))))
                .orElse(ResponseEntity.ok(ApiResponse.of(null)));
    }

    @GetMapping("/{timetableId}")
    @Operation(summary = "時間割詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> getTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId) {
        TimetableEntity entity = timetableService.getById(timetableId, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toResponse(entity)));
    }

    @PatchMapping("/{timetableId}")
    @Operation(summary = "時間割更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> updateTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId,
            @Valid @RequestBody UpdateTimetableRequest request) {
        TimetableVisibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(TimetableVisibility.class, request.getVisibility(), "visibility") : null;
        var data = new TimetableService.UpdateTimetableData(
                request.getName(), visibility,
                request.getEffectiveFrom(), request.getEffectiveUntil(),
                request.getWeekPatternEnabled(), request.getWeekPatternBaseDate(),
                request.getPeriodOverride(), request.getNotes());
        TimetableEntity entity = timetableService.update(timetableId, teamId, data, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toResponse(entity)));
    }

    @DeleteMapping("/{timetableId}")
    @Operation(summary = "時間割削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId) {
        timetableService.delete(timetableId, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{timetableId}/activate")
    @Operation(summary = "時間割有効化")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "有効化成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> activateTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId) {
        TimetableEntity entity = timetableService.activate(timetableId, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toResponse(entity)));
    }

    @PostMapping("/{timetableId}/archive")
    @Operation(summary = "時間割アーカイブ")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "アーカイブ成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> archiveTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId) {
        TimetableEntity entity = timetableService.archive(timetableId, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toResponse(entity)));
    }

    @PostMapping("/{timetableId}/revert-to-draft")
    @Operation(summary = "下書きに戻す")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "戻し成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> revertToDraft(
            @PathVariable Long teamId,
            @PathVariable Long timetableId) {
        TimetableEntity entity = timetableService.revertToDraft(timetableId, teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toResponse(entity)));
    }

    @PostMapping("/{timetableId}/duplicate")
    @Operation(summary = "時間割複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<TimetableResponse>> duplicateTimetable(
            @PathVariable Long teamId,
            @PathVariable Long timetableId,
            @Valid @RequestBody DuplicateTimetableRequest request) {
        var data = new TimetableService.DuplicateTimetableData(
                request.getTargetTermId(), request.getName(),
                request.getEffectiveFrom(), request.getEffectiveUntil(),
                SecurityUtils.getCurrentUserId(), termScopeResolver.usableOrganizationIds(teamId));
        TimetableEntity entity = timetableService.duplicate(timetableId, teamId, data, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(toResponse(entity)));
    }

    @GetMapping("/{timetableId}/weekly")
    @Operation(summary = "週間表示")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<WeeklyViewResponse>> getWeeklyView(
            @PathVariable Long teamId,
            @PathVariable Long timetableId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekOf) {
        TimetableEntity timetable = timetableService.getById(timetableId, teamId, SecurityUtils.getCurrentUserId());
        LocalDate targetDate = weekOf != null ? weekOf : LocalDate.now();
        TimetableSlotService.WeeklyViewData viewData =
                slotService.getWeeklyView(timetableId, timetable, targetDate, SecurityUtils.getCurrentUserId());

        // WeeklyViewData → WeeklyViewResponse に変換
        Map<String, WeeklyViewResponse.DayInfo> days = viewData.days().entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> {
                            TimetableSlotService.DayViewData dayData = entry.getValue();
                            List<WeeklyViewResponse.SlotInfo> slotInfos = dayData.slots().stream()
                                    .map(slot -> WeeklyViewResponse.SlotInfo.builder()
                                            .periodNumber(slot.periodNumber())
                                            .subjectName(slot.subjectName())
                                            .teacherName(slot.teacherName())
                                            .roomName(slot.roomName())
                                            .color(slot.color())
                                            .notes(slot.notes())
                                            .isChanged(slot.isChanged())
                                            .originalSubject(slot.originalSubject())
                                            .changeType(slot.changeType() != null ? slot.changeType().name() : null)
                                            .changeReason(slot.changeReason())
                                            .build())
                                    .toList();
                            return WeeklyViewResponse.DayInfo.builder()
                                    .date(dayData.date())
                                    .isDayOff(dayData.isDayOff())
                                    .dayOffReason(dayData.dayOffReason())
                                    .slots(slotInfos)
                                    .build();
                        },
                        (a, b) -> a,
                        java.util.LinkedHashMap::new
                ));

        // periods は現時点では空リスト（時限定義はTimetablePeriodTemplateServiceから取得可能だが
        // timetableId→teamId→orgId のルックアップが必要なためControllerでは省略し、
        // フロントエンドは別途 GET /organizations/{id}/timetable-periods で取得する）
        List<WeeklyViewResponse.PeriodInfo> periodInfos = List.of();

        var response = WeeklyViewResponse.builder()
                .timetableId(viewData.timetableId())
                .timetableName(timetable.getName())
                .weekStart(viewData.weekStart())
                .weekEnd(viewData.weekEnd())
                .weekPatternEnabled(viewData.weekPatternEnabled())
                .currentWeekPattern(viewData.currentWeekPattern().name())
                .periods(periodInfos)
                .days(days)
                .build();
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /** 単一の時間割を応答へ変換する（学期名を 1 件引く）。 */
    private TimetableResponse toResponse(TimetableEntity entity) {
        return toResponse(entity, timetableService.getTermNames(entity.getTeamId(),
                termScopeResolver.usableOrganizationIds(entity.getTeamId()), List.of(entity.getTermId())));
    }

    private TimetableResponse toResponse(TimetableEntity entity, Map<Long, String> termNames) {
        return new TimetableResponse(
                entity.getId(), entity.getName(), entity.getTermId(),
                termNames.get(entity.getTermId()),
                entity.getStatus().name(), entity.getVisibility().name(),
                entity.getEffectiveFrom(), entity.getEffectiveUntil(),
                entity.getWeekPatternEnabled(), entity.getWeekPatternBaseDate(),
                entity.getPeriodOverride(), entity.getNotes(), entity.getCreatedAt());
    }
}
