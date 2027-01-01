package com.mannschaft.app.tournament.dto.publicview;

import io.swagger.v3.oas.annotations.media.Schema;

import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.entity.TournamentStatDefEntity;
import com.mannschaft.app.tournament.entity.TournamentTiebreakerEntity;

import java.time.LocalDate;
import java.util.List;

/**
 * 公開大会（一覧の 1 件・詳細。CMP-261216-1827 AC-4）。
 *
 * <p>ログイン後画面と共有の {@code TournamentResponse} と違い、作成者 ID・version・テンプレート ID・
 * 前大会 ID・公開範囲（常に PUBLIC）を持たない。一覧では {@code tiebreakers} / {@code statDefs} は空。</p>
 */
public record PublicTournamentResponse(
        Long id,
        Long organizationId,
        String name,
        String description,
        String format,
        String sport,
        String season,
        LocalDate startDate,
        LocalDate endDate,
        String status,
        String leagueRoundType,
        Integer knockoutLegs,
        Scoring scoring,
        List<Tiebreaker> tiebreakers,
        List<StatDef> statDefs) {

    /**
     * 大会エンティティから公開用の応答を作る（一覧では tiebreakers / statDefs に空を渡す）。
     */
    public static PublicTournamentResponse from(TournamentEntity t,
                                                List<TournamentTiebreakerEntity> tiebreakers,
                                                List<TournamentStatDefEntity> statDefs) {
        return new PublicTournamentResponse(
                t.getId(), t.getOrganizationId(), t.getName(), t.getDescription(),
                t.getFormat() != null ? t.getFormat().name() : null,
                t.getSport(), t.getSeason(), t.getStartDate(), t.getEndDate(),
                t.getStatus() != null ? t.getStatus().name() : null,
                t.getLeagueRoundType() != null ? t.getLeagueRoundType().name() : null,
                t.getKnockoutLegs(),
                new Scoring(t.getWinPoints(), t.getDrawPoints(), t.getLossPoints(),
                        t.getHasDraw(), t.getHasSets(), t.getSetsToWin(),
                        t.getHasExtraTime(), t.getHasPenalties(), t.getScoreUnitLabel()),
                tiebreakers.stream().map(tb -> new Tiebreaker(tb.getPriority(),
                        tb.getCriteria() != null ? tb.getCriteria().name() : null,
                        tb.getDirection() != null ? tb.getDirection().name() : null)).toList(),
                statDefs.stream().map(d -> new StatDef(d.getStatKey(), d.getName(), d.getUnit(),
                        d.getDataType() != null ? d.getDataType().name() : null,
                        d.getIsRankingTarget(), d.getRankingLabel(), d.getSortOrder())).toList());
    }

    /** 勝点・スコアの規則。 */
    @Schema(name = "PublicTournamentScoring")
    public record Scoring(
            Integer winPoints, Integer drawPoints, Integer lossPoints,
            Boolean hasDraw, Boolean hasSets, Integer setsToWin,
            Boolean hasExtraTime, Boolean hasPenalties, String scoreUnitLabel) {
    }

    /** 順位決定の基準。 */
    @Schema(name = "PublicTournamentTiebreaker")
    public record Tiebreaker(Integer priority, String criteria, String direction) {
    }

    /** 個人成績の項目（ランキングの statKey の一覧）。 */
    @Schema(name = "PublicTournamentStatDef")
    public record StatDef(
            String statKey, String name, String unit, String dataType,
            Boolean isRankingTarget, String rankingLabel, Integer sortOrder) {
    }
}
