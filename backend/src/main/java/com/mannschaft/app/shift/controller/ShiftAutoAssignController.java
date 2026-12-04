package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.AssignmentRunResponse;
import com.mannschaft.app.shift.dto.AutoAssignRequest;
import com.mannschaft.app.shift.dto.ConfirmAutoAssignRequest;
import com.mannschaft.app.shift.dto.VisualReviewConfirmRequest;
import com.mannschaft.app.shift.service.ShiftAutoAssignFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * シフト自動割当コントローラー。自動割当の実行・確定・破棄・履歴取得 API を提供する。
 *
 * <p><b>認可（認可根治 Wave7）:</b> scope（チーム）はパス変数ではなくスケジュール／実行ログ実体から
 * 解決するため {@code @PreAuthorize} の SpEL では表現できない。真の強制点は
 * {@link com.mannschaft.app.shift.service.ShiftAutoAssignFacade} 内（全 public 入口に per-scope 管理者認可。tx の外）に置く。</p>
 *
 * <p><b>機能フラグによる停止（F03.5 §11.1・戦役B-1）:</b> 時刻を見ない割当が二重割当を生むため、
 * {@code FEATURE_SHIFT_AUTO_ASSIGN_ENABLED} を既定 OFF で seed し、本クラスを
 * <b>クラスレベル</b>で塞いでいる。メソッド単位で付けると将来エンドポイントが増えたときに
 * 付け忘れる（同ドメインの {@code ShiftScheduleController} は 9 本中 8 本で付け忘れている）。
 * FE だけを外しても API 直叩きで {@code shift_slots.assigned_user_ids} が汚れるため、入口で塞ぐ。</p>
 *
 * <p><b>既知の制約（設計書 §11.1.3 の申し送り）:</b> フラグ OFF では目視確認 API も塞がるため、
 * 未確認の {@code SUCCEEDED} run を持つシフト表は公開できなくなる。これは仕様であり、
 * 「守るべき実データが無い」という現在の前提に依存する。本番データがある状態で改めて OFF に
 * する場合は段階的停止か後始末 2 経路のゲート例外化が必須。</p>
 */
@RestController
@RequestMapping("/api/v1/shifts")
@Tag(name = "シフト自動割当", description = "F03.5 シフト自動割当の実行・確定・破棄・履歴管理")
@RequiredArgsConstructor
@RequireFeature({"FEATURE_SHIFT_AUTO_ASSIGN_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
public class ShiftAutoAssignController {

    private final ShiftAutoAssignFacade autoAssignFacade;

    /**
     * 自動割当を実行する。
     */
    @PostMapping("/schedules/{scheduleId}/auto-assign")
    @Operation(summary = "自動割当実行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "割当実行成功")
    public ResponseEntity<ApiResponse<AssignmentRunResponse>> runAutoAssign(
            @PathVariable Long scheduleId,
            @Valid @RequestBody AutoAssignRequest request) {
        AssignmentRunResponse response = autoAssignFacade.runAutoAssign(
                scheduleId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 自動割当提案を確定する。
     */
    @PostMapping("/schedules/{scheduleId}/auto-assign/confirm")
    @Operation(summary = "自動割当提案確定")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "確定成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "同じシフト表内で時間が重なる割当（SHIFT_042）。新たに確定する提案（PROPOSED）が、既存の割当または"
                    + "同時に確定する別の提案と重なるとき。重なる相手の枠を error.details.conflicts で返し、提案の状態も枠の割当も"
                    + "変えない（すでに CONFIRMED の提案の再確定は判定せず冪等）。SHIFT_042 以外の 409 では"
                    + " details は conflicts を持たない",
            content = @io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(
                    implementation = com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse.class)))
    public ResponseEntity<Void> confirmAutoAssign(
            @PathVariable Long scheduleId,
            @Valid @RequestBody ConfirmAutoAssignRequest request) {
        autoAssignFacade.confirmAutoAssign(scheduleId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok().build();
    }

    /**
     * 自動割当提案を破棄する。
     */
    @DeleteMapping("/schedules/{scheduleId}/auto-assign")
    @Operation(summary = "自動割当提案破棄")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "破棄成功")
    public ResponseEntity<Void> revokeAutoAssign(
            @PathVariable Long scheduleId,
            @RequestBody Long runId) {
        autoAssignFacade.revokeAutoAssign(scheduleId, runId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 自動割当実行履歴一覧を取得する。
     */
    @GetMapping("/schedules/{scheduleId}/assignment-runs")
    @Operation(summary = "自動割当実行履歴一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<AssignmentRunResponse>>> getAssignmentRuns(
            @PathVariable Long scheduleId) {
        List<AssignmentRunResponse> responses =
                autoAssignFacade.getAssignmentRuns(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * 自動割当実行ログ詳細を取得する（割当提案一覧を含む）。
     */
    @GetMapping("/assignment-runs/{runId}")
    @Operation(summary = "自動割当実行ログ詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<AssignmentRunResponse>> getAssignmentRunDetail(
            @PathVariable Long runId) {
        AssignmentRunResponse response =
                autoAssignFacade.getAssignmentRunDetail(runId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 目視確認を完了させる。
     */
    @PostMapping("/assignment-runs/{runId}/confirm-visual-review")
    @Operation(summary = "目視確認完了")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "確認完了")
    public ResponseEntity<Void> confirmVisualReview(
            @PathVariable Long runId,
            @RequestBody(required = false) @Valid VisualReviewConfirmRequest request) {
        String note = request != null ? request.note() : null;
        autoAssignFacade.confirmVisualReview(runId, note, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok().build();
    }
}
