package com.mannschaft.app.gamification.controller;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.gamification.GamificationMapper;
import com.mannschaft.app.gamification.PeriodType;
import com.mannschaft.app.gamification.dto.RankingResponse;
import com.mannschaft.app.gamification.entity.RankingSnapshotEntity;
import com.mannschaft.app.gamification.service.GamificationRankingService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * ゲーミフィケーション・ランキングコントローラー。
 * チームスコープのランキング取得APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/gamification/rankings")
@RequiredArgsConstructor
public class GamificationRankingController {

    /** 順位表の集計後に物理削除された利用者の表示名。 */
    private static final String UNKNOWN_USER_NAME = "不明なユーザー";

    private final GamificationRankingService gamificationRankingService;
    private final NameResolverService nameResolverService;
    private final GamificationMapper gamificationMapper;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * ランキングを取得する。
     *
     * @param teamId      チームID
     * @param periodType  期間種別（デフォルト: WEEKLY）
     * @param periodLabel 期間ラベル（例: 2026-W13。省略時は現在期間を自動生成）
     * @return ランキング一覧
     */
    @GetMapping
    @RequireFeature("FEATURE_GAMIFICATION_ENABLED")
    public ApiResponse<List<RankingResponse>> getRanking(
            @PathVariable Long teamId,
            @RequestParam(defaultValue = "WEEKLY") PeriodType periodType,
            @RequestParam(required = false) String periodLabel) {
        Long userId = SecurityUtils.getCurrentUserId();
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, "TEAM");

        String resolvedLabel = (periodLabel != null && !periodLabel.isBlank())
                ? periodLabel
                : gamificationRankingService.buildPeriodLabel(periodType, LocalDate.now());

        List<RankingSnapshotEntity> rankings = gamificationRankingService
                .getRanking("TEAM", teamId, periodType, resolvedLabel)
                .getData();
        // 表示名は実名。利用者は別ドメインなので、順位表の取得が終わった後に 1 回の照会でまとめて引く
        Map<Long, String> names = nameResolverService.resolveUserFullNames(
                rankings.stream().map(RankingSnapshotEntity::getUserId).distinct().toList());
        List<RankingResponse> responses = rankings.stream()
                .map(ranking -> gamificationMapper.toRankingResponse(
                        ranking, names.getOrDefault(ranking.getUserId(), UNKNOWN_USER_NAME)))
                .toList();

        return ApiResponse.of(responses);
    }
}
