package com.mannschaft.app.tournament.dto.publicview;

/**
 * 公開大会の参加チーム（CMP-261216-1827 AC-2）。user ID・連絡先・メンバー情報は持たない。
 *
 * @param participantId 参加 ID
 * @param displayName   表示名（{@link PublicTeamRef} と同じ規則。解決できなければ null）
 * @param teamSlug      公開チームの slug。非公開・アーカイブ済みのチームは null
 * @param seed          シード順
 * @param status        参加状態（REGISTERED / ACTIVE / WITHDRAWN 等）
 */
public record PublicParticipantResponse(
        Long participantId, String displayName, String teamSlug, Integer seed, String status) {
}
