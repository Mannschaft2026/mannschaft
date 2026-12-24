package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.MyConfirmedSlotResponse;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
import com.mannschaft.app.shift.service.ShiftMyService;
import com.mannschaft.app.shift.service.ShiftSwapService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

import java.util.List;

/**
 * ログインユーザー自身のシフト情報コントローラー。
 *
 * <p>GET /api/v1/shifts/my/** に対応するユーザー向けシフト照会APIを提供する。
 * 全エンドポイントは認証済みユーザーのみアクセス可能（SecurityConfig の authenticated() により保護）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/shifts/my")
@Tag(name = "マイシフト", description = "F03.5 ログインユーザー自身のシフト照会")
@RequiredArgsConstructor
public class ShiftMyController {

    private final ShiftMyService shiftMyService;
    private final ShiftSwapService shiftSwapService;

    /**
     * ログインユーザーの確定シフト枠一覧を取得する。
     *
     * <p>ShiftAssignment.status = CONFIRMED の割当のみを返す。
     * 日付昇順・開始時刻昇順でソートされる。</p>
     *
     * @return 確定シフト枠レスポンスのリスト
     */
    @SelfScopedEndpoint("ShiftMyService#getMyConfirmedSlots がSecurityUtils.getCurrentUserId()のみを対象に"
            + "確定シフトを検索する")
    @GetMapping("/confirmed-slots")
    @Operation(summary = "確定シフト一覧取得", description = "ログインユーザーの確定済みシフト枠を一覧で取得する")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<MyConfirmedSlotResponse>>> getMyConfirmedSlots() {
        Long userId = SecurityUtils.getCurrentUserId();
        List<MyConfirmedSlotResponse> responses = shiftMyService.getMyConfirmedSlots(userId);
        return ResponseEntity.ok(ApiResponse.of(responses));
    }
    /**
     * 親シフト表の公開状態にかかわらず、本人が提出した交代申請の保存履歴を取得する。
     * 親シフト表や枠の情報は補完せず、詳細・割当の閲覧権限も変更しない。
     *
     * @return 本人の交代申請履歴
     */
    @SelfScopedEndpoint("ShiftSwapService#listMySwapRequests がSecurityUtils.getCurrentUserId()のみを対象に"
            + "本人が提出した交代申請を検索する")
    @GetMapping("/swap-requests")
    @Operation(summary = "本人の交代申請履歴取得", description = "親シフト表の公開状態によらず本人の保存済み交代申請を取得する")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未認証")
    public ResponseEntity<ApiResponse<List<SwapRequestResponse>>> listMySwapRequests() {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(shiftSwapService.listMySwapRequests(userId)));
    }
}
