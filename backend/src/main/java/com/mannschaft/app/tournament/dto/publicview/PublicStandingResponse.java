package com.mannschaft.app.tournament.dto.publicview;

import java.time.Instant;

/**
 * 公開大会の順位表の 1 行（CMP-261216-1827 AC-4）。チームは {@link PublicTeamRef}（内部 ID なし）。
 */
public record PublicStandingResponse(
        PublicTeamRef team,
        Integer rank,
        Integer played,
        Integer wins,
        Integer draws,
        Integer losses,
        Integer scoreFor,
        Integer scoreAgainst,
        Integer scoreDifference,
        Integer points,
        Integer bonusPoints,
        Integer setsWon,
        Integer setsLost,
        String form,
        String promotionZone,
        Instant lastCalculatedAt) {
}
