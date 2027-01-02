package com.mannschaft.app.tournament.dto.publicview;

import java.time.Instant;

/**
 * 公開大会の試合（節ごとの結果・ブラケットの枠。CMP-261216-1827 AC-3・AC-14）。
 *
 * <p>スコア修正理由（notes）・個人成績（user ID を含む）・version は持たない。BYE や未確定で枠にチームが
 * 入っていないときは {@code home} / {@code away} が null。</p>
 */
public record PublicFixtureResponse(
        Long id,
        Long matchdayId,
        Integer matchNumber,
        Instant scheduledDatetime,
        String venue,
        PublicTeamRef home,
        PublicTeamRef away,
        Long winnerParticipantId,
        Integer homeScore,
        Integer awayScore,
        Integer homePenaltyScore,
        Integer awayPenaltyScore,
        String result,
        Integer leg,
        String status,
        Long nextMatchId,
        String nextMatchSlot) {
}
