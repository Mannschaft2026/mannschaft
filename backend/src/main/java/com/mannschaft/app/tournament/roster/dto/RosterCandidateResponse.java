package com.mannschaft.app.tournament.roster.dto;

/**
 * 試合メンバー表の選手候補（提出者のチームの割当可能メンバー・CMP-261201-2239）。
 */
public record RosterCandidateResponse(
        Long userId,
        String displayName
) {
}
