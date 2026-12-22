package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
import com.mannschaft.app.shift.service.ShiftSwapFacade;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * シフト交代リクエストコントローラー。交代申請・承諾・承認フローAPIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/shifts/swap-requests")
@Tag(name = "シフト交代リクエスト管理", description = "F03.5 シフト交代リクエストの申請・承認フロー")
@RequiredArgsConstructor
public class ShiftSwapController {

    private final ShiftSwapFacade swapFacade;


    /**
     * 指定チームの交代リクエスト一覧を取得する。
     *
     * <p>CMP-260908-2116: 承諾できる立場の一般メンバーが「承諾すべき依頼」を一覧できないと
     * UI から承諾操作へ到達できないため、当該チームのメンバー（SUPPORTER 不可）にも開く。
     * ただし一般メンバーには<b>自分に関係する依頼のみ</b>を返す（絞り込みは Service 側で行う。
     * 交代理由には私的な内容が書かれうるため、FE で隠すのではなくレスポンスに乗せない）。</p>
     *
     * <p>認可根治 Wave6: 取得範囲を単一チームに閉じるため {@code teamId} を必須とする。
     * 同ドメインの兄弟 API（{@code ShiftPositionController#listPositions} の {@code teamId}、
     * {@code ShiftRequestController#listRequests} の {@code scheduleId}）と同じく、
     * 一覧 API は明示の scope パラメータを取る規約に揃えた。</p>
     */
    @GetMapping
    @Operation(summary = "交代リクエスト一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<SwapRequestResponse>>> listSwapRequests(
            @RequestParam Long teamId,
            @RequestParam(required = false) String status) {
        List<SwapRequestResponse> responses =
                swapFacade.listSwapRequests(teamId, status, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /**
     * 交代リクエストを作成する。
     */
    @PostMapping
    @Operation(summary = "交代リクエスト作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<SwapRequestResponse>> createSwapRequest(
            @Valid @RequestBody CreateSwapRequestRequest request) {
        SwapRequestResponse response = swapFacade.createSwapRequest(request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 交代リクエストを承諾する（交代相手）。
     */
    @PostMapping("/{swapId}/accept")
    @Operation(summary = "交代リクエスト承諾")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "承諾成功")
    public ResponseEntity<ApiResponse<SwapRequestResponse>> acceptSwapRequest(
            @PathVariable Long swapId) {
        SwapRequestResponse response = swapFacade.acceptSwapRequest(swapId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 交代リクエストを承認・却下する（管理者）。
     */
    @PostMapping("/{swapId}/resolve")
    @Operation(summary = "交代リクエスト承認・却下")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "処理成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "承認時に、受諾者が同じシフト表の時間が重なる別の枠にいる、またはその枠にすでにいる（SHIFT_042）。"
                    + "重なる相手の枠を error.details.conflicts で返し、交代依頼・枠・履歴のどれも変えない。"
                    + "ほかに状態競合の 409 もある（その場合 details は conflicts を持たない）",
            content = @io.swagger.v3.oas.annotations.media.Content(schema = @io.swagger.v3.oas.annotations.media.Schema(
                    implementation = com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse.class)))
    public ResponseEntity<ApiResponse<SwapRequestResponse>> resolveSwapRequest(
            @PathVariable Long swapId,
            @Valid @RequestBody ResolveSwapRequestRequest request) {
        SwapRequestResponse response = swapFacade.resolveSwapRequest(swapId, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 交代リクエストをキャンセルする。
     */
    @DeleteMapping("/{swapId}")
    @Operation(summary = "交代リクエストキャンセル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "キャンセル成功")
    public ResponseEntity<Void> cancelSwapRequest(
            @PathVariable Long swapId) {
        swapFacade.cancelSwapRequest(swapId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
