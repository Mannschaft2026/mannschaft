package com.mannschaft.app.tournament.dto.publicview;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Map;

/**
 * 公開大会の対戦マトリクス（CMP-261216-1827 AC-4）。
 *
 * @param participants 軸のチーム（シード順）
 * @param cells        {@code "{homeParticipantId}_{awayParticipantId}"} → 交差点の結果
 */
public record PublicMatrixResponse(List<PublicTeamRef> participants, Map<String, Cell> cells) {

    /** 交差点の結果。 */
    @Schema(name = "PublicMatrixCell")
    public record Cell(Long matchId, Integer homeScore, Integer awayScore, String result) {
    }
}
