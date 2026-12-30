package com.mannschaft.app.tournament.dto.publicview;

import java.time.LocalDate;
import java.util.List;

/**
 * 公開大会の節と、その節の試合（CMP-261216-1827 AC-3）。
 */
public record PublicMatchdayResponse(
        Long id,
        String name,
        Integer matchdayNumber,
        LocalDate scheduledDate,
        String status,
        List<PublicFixtureResponse> matches) {
}
