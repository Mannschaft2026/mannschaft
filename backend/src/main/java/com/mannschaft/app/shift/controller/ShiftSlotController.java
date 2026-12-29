package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.BulkCreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.CreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentPatchRequest;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import com.mannschaft.app.shift.service.ShiftSlotFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * シフト枠コントローラー。シフト枠のCRUD・一括操作APIを提供する。
 *
 * <p><b>認可（認可根治 Wave6）:</b> 本コントローラーは全エンドポイントが無認可で、
 * 認証さえ通れば任意チームのシフト枠を閲覧・改変・割当できる状態だった。
 * scope は<b>パス変数でなくスケジュール実体由来</b>（{@code scheduleId} / {@code slotId} から
 * 解決した teamId）のため {@code @accessGuard} の SpEL では表現できない。よって宣言は
 * {@code isAuthenticated()} に留め、真の per-scope 認可は {@link ShiftSlotFacade} 内で
 * 強制する（参照=メンバー かつ SUPPORTER 不可 / 更新・割当=ADMIN 以上）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/shifts")
@Tag(name = "シフト枠管理", description = "F03.5 シフト枠のCRUD・一括操作")
@RequiredArgsConstructor
public class ShiftSlotController {

    private final ShiftSlotFacade slotFacade;

    /**
     * スケジュールのシフト枠一覧を取得する。
     */
    @GetMapping("/schedules/{scheduleId}/slots")
    @Operation(summary = "シフト枠一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<List<ShiftSlotResponse>>> listSlots(
            @PathVariable Long scheduleId) {
        List<ShiftSlotResponse> responses = slotFacade.listSlots(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * シフト枠を作成する。
     */
    @PostMapping("/schedules/{scheduleId}/slots")
    @Operation(summary = "シフト枠作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<ShiftSlotResponse>> createSlot(
            @PathVariable Long scheduleId,
            @Valid @RequestBody CreateShiftSlotRequest request) {
        ShiftSlotResponse response = slotFacade.createSlot(
                scheduleId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * シフト枠を一括作成する。
     */
    @PostMapping("/schedules/{scheduleId}/slots/bulk")
    @Operation(summary = "シフト枠一括作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "一括作成成功")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<List<ShiftSlotResponse>>> bulkCreateSlots(
            @PathVariable Long scheduleId,
            @Valid @RequestBody BulkCreateShiftSlotRequest request) {
        List<ShiftSlotResponse> responses = slotFacade.bulkCreateSlots(
                scheduleId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(responses));
    }

    /**
     * シフト枠を更新する。
     */
    @PatchMapping("/slots/{slotId}")
    @Operation(summary = "シフト枠更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "同じシフト表内で時間が重なる割当（SHIFT_042）。割当を置換して新しく入る人、または日付・時刻の変更後に"
                    + "枠にいる人が、同じシフト表の別の枠と重なるとき。重なる相手の枠を error.details.conflicts で返し、何も保存しない。"
                    + "ほかに変更依頼の確認要求（SHIFT_048）などの 409 もある（その場合 details は conflicts を持たない）",
            content = @io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(
                    implementation = com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse.class)))
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<ShiftSlotResponse>> updateSlot(
            @PathVariable Long slotId,
            @Valid @RequestBody UpdateShiftSlotRequest request) {
        ShiftSlotResponse response = slotFacade.updateSlot(
                slotId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * シフト枠を削除する。
     */
    @DeleteMapping("/slots/{slotId}")
    @Operation(summary = "シフト枠削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "公開予約と競合（SHIFT_018）または公開済み・アーカイブ済みの親シフト表（SHIFT_012）。"
                    + "両方に該当する場合は SHIFT_018 を返す",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            implementation = com.mannschaft.app.common.ErrorResponse.class)))
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> deleteSlot(
            @PathVariable Long slotId) {
        slotFacade.deleteSlot(slotId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * スロットの割当ユーザーを差分更新する。
     * 楽観ロック競合時は 409 Conflict を返す。
     */
    @PatchMapping("/slots/{slotId}/assignments")
    @Operation(summary = "スロット差分割当更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "競合。同じシフト表内で時間が重なる割当（SHIFT_042）は、重なる相手の枠を error.details.conflicts で返し"
                    + "何も保存しない（部分重なり・包含・日またぎを含む。端点が接するだけは重ならない）。"
                    + "ほかに楽観ロック（SHIFT_018）・必要人数超過（SHIFT_017）の 409 もある（その場合 details は conflicts を持たない）",
            content = @io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(
                    implementation = com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse.class)))
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<ShiftSlotResponse>> patchSlotAssignments(
            @PathVariable Long slotId,
            @Valid @RequestBody SlotAssignmentPatchRequest request) {
        ShiftSlotResponse response = slotFacade.patchSlotAssignments(
                slotId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 割当メンバーを同じシフト表の別の枠へ 1 トランザクションで移す（CMP-261010-1432 P）。
     * 拒否（version 不一致・満員・移動元に不在等）ではどちらの枠も変わらない。
     */
    @PostMapping("/slots/{slotId}/assignments/move")
    @Operation(summary = "スロット間の割当移動")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "移動成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "競合。移動先の枠が同じシフト表の別の枠（移動元以外）と時間が重なる、または移動先にすでにいる（SHIFT_042）ときは、"
                    + "重なる相手の枠を error.details.conflicts で返し、どちらの枠も変えない。"
                    + "ほかに楽観ロック・移動元に不在の 409 もある（その場合 details は conflicts を持たない）",
            content = @io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(
                    implementation = com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse.class)))
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<SlotAssignmentMoveResponse>> moveSlotAssignment(
            @PathVariable Long slotId,
            @Valid @RequestBody SlotAssignmentMoveRequest request) {
        SlotAssignmentMoveResponse response = slotFacade.moveAssignment(
                slotId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
