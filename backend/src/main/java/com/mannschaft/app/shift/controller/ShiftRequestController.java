package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.AdminShiftRequestInputRequest;
import com.mannschaft.app.shift.dto.CreateShiftRequestRequest;
import com.mannschaft.app.shift.dto.ShiftRequestResponse;
import com.mannschaft.app.shift.dto.ShiftRequestSummaryResponse;
import com.mannschaft.app.shift.dto.UpdateShiftRequestRequest;
import com.mannschaft.app.shift.service.ShiftRequestFacade;
import com.mannschaft.app.shift.service.ShiftRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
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

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * シフト希望コントローラー。シフト希望の提出・更新・サマリー取得APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/shifts")
@Tag(name = "シフト希望管理", description = "F03.5 シフト希望の提出・管理")
@RequiredArgsConstructor
public class ShiftRequestController {

    /** 認可を伴う EP が呼ぶ（認可は tx の外の Facade。CMP-260923-0954 W1）。 */
    private final ShiftRequestFacade requestFacade;
    /** {@code @SelfScopedEndpoint} の自分の一覧だけが直接呼ぶ（構造的に自己スコープ）。 */
    private final ShiftRequestService requestService;


    /**
     * スケジュールのシフト希望一覧を取得する。
     */
    @GetMapping("/requests")
    @Operation(summary = "シフト希望一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ShiftRequestResponse>>> listRequests(
            @RequestParam Long scheduleId) {
        List<ShiftRequestResponse> responses =
                requestFacade.listRequests(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * 自分のシフト希望一覧を取得する。
     */
    // ShiftRequestService#listMyRequests がSecurityUtils.getCurrentUserId()のみを対象に自身の希望を返す。
    @SelfScopedEndpoint("ShiftRequestService#listMyRequests が呼び出し元 userId のみを検索条件に使う")
    @GetMapping("/my/requests")
    @Operation(summary = "マイシフト希望一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ShiftRequestResponse>>> listMyRequests() {
        List<ShiftRequestResponse> responses = requestService.listMyRequests(SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * シフト希望を提出する。
     */
    @PostMapping("/requests")
    @Operation(summary = "シフト希望提出")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "提出成功")
    public ResponseEntity<ApiResponse<ShiftRequestResponse>> submitRequest(
            @Valid @RequestBody CreateShiftRequestRequest request) {
        ShiftRequestResponse response = requestFacade.submitRequest(request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * シフト管理者がメンバーのシフト希望を新規入力する（CMP-261204-2259）。
     * 他人分の変更・削除は {@code PATCH}・{@code DELETE /requests/{requestId}} を管理者が呼ぶと管理者入力として扱う。
     */
    @PostMapping("/requests/admin-input")
    @Operation(summary = "シフト希望の管理者入力")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "入力成功")
    public ResponseEntity<ApiResponse<ShiftRequestResponse>> submitAdminInput(
            @Valid @RequestBody AdminShiftRequestInputRequest request) {
        ShiftRequestResponse response = requestFacade.submitAdminInput(request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * シフト希望を更新する。
     */
    @PatchMapping("/requests/{requestId}")
    @Operation(summary = "シフト希望更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ShiftRequestResponse>> updateRequest(
            @PathVariable Long requestId,
            @Valid @RequestBody UpdateShiftRequestRequest request) {
        ShiftRequestResponse response = requestFacade.updateRequest(requestId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * シフト希望を削除する。
     */
    @DeleteMapping("/requests/{requestId}")
    @Operation(summary = "シフト希望削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteRequest(
            @PathVariable Long requestId) {
        requestFacade.deleteRequest(requestId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * シフト希望提出サマリーを取得する。
     */
    @GetMapping("/requests/summary")
    @Operation(summary = "シフト希望提出サマリー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ShiftRequestSummaryResponse>> getRequestSummary(
            @RequestParam Long scheduleId) {
        ShiftRequestSummaryResponse response =
                requestFacade.getRequestSummary(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
