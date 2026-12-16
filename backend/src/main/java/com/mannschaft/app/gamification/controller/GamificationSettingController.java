package com.mannschaft.app.gamification.controller;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.gamification.GamificationMapper;
import com.mannschaft.app.gamification.dto.GamificationUserSettingResponse;
import com.mannschaft.app.gamification.dto.UpdateGamificationUserSettingRequest;
import com.mannschaft.app.gamification.service.GamificationSettingService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ゲーミフィケーション・ユーザー設定コントローラー。
 * チームスコープのゲーミフィケーションユーザー設定取得・更新APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/gamification/settings")
@RequiredArgsConstructor
public class GamificationSettingController {

    private final GamificationSettingService gamificationSettingService;
    private final GamificationMapper gamificationMapper;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 自分のゲーミフィケーション設定を取得する。
     *
     * @param teamId チームID
     * @return ユーザーゲーミフィケーション設定
     */
    @GetMapping("/me")
    public ApiResponse<GamificationUserSettingResponse> getMySetting(@PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, "TEAM");
        return ApiResponse.of(
                gamificationMapper.toSettingResponse(
                        gamificationSettingService.getMySetting(userId, "TEAM", teamId).getData()
                )
        );
    }

    /**
     * 自分のゲーミフィケーション設定を更新する。
     *
     * @param teamId  チームID
     * @param request 更新リクエスト
     * @return 更新後のユーザーゲーミフィケーション設定
     */
    @PutMapping("/me")
    public ApiResponse<GamificationUserSettingResponse> updateMySetting(
            @PathVariable Long teamId,
            @Valid @RequestBody UpdateGamificationUserSettingRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 本人の設定を更新するだけの書き込み（応答も本人の設定のみ）。中身を返さない書き込み用の在籍確認
        scopeContentAccessGate.checkMembershipForWrite(userId, teamId, "TEAM");
        return ApiResponse.of(
                gamificationMapper.toSettingResponse(
                        gamificationSettingService.updateMySetting(
                                userId, "TEAM", teamId,
                                request.showInRanking(),
                                request.showBadges()
                        ).getData()
                )
        );
    }
}
