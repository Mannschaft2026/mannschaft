package com.mannschaft.app.tournament.dto.publicview;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;

/**
 * 公開大会の個人ランキングの 1 行（CMP-261216-1827 AC-4）。選手の user ID は持たない。
 *
 * <p>{@code displayName} / {@code anonymized} / {@code avatarUrl} は F19.1 本人可視性で解決した値
 * （ログイン後画面の {@code IndividualRankingResponse} と同じ解決結果）。</p>
 */
public record PublicRankingResponse(
        Integer rank,
        Long participantId,
        String displayName,
        Boolean anonymized,
        String avatarUrl,
        Integer matchesPlayed,
        String statKey,
        String rankingLabel,
        Integer totalValueInt,
        BigDecimal totalValueDecimal,
        LocalTime totalValueTime,
        Instant lastCalculatedAt) {
}
