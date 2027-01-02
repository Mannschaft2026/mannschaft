package com.mannschaft.app.tournament.dto.publicview;

/**
 * 公開大会ページの「枠に入るチーム」（CMP-261216-1827）。
 *
 * <p>{@code displayName} は大会での表示名（参加登録の表示名、無ければ主催組織に ACTIVE 加盟中のチームの名前。
 * F08.7 参加チームの名前解決と同じ規則）。解決できないときは {@code null} で、{@code "Team {id}"} のような
 * 代わり名は作らない。{@code teamSlug} は公開チーム（PUBLIC・ACTIVE・未アーカイブ・未削除）のときだけ返し、
 * 主催組織に ACTIVE 加盟中の非公開チームは名前だけ出してリンク先（slug）を出さない（マスター裁定 D-3）。
 * アーカイブ済み・削除済み・非加盟のチームは名前も null（F08.7 参加チームの名前解決・ログイン後画面と同じ）。
 * チームの内部 ID は返さない。</p>
 *
 * @param participantId 参加 ID（大会内の識別子）
 * @param displayName   表示名。解決できなければ null
 * @param teamSlug      公開チームの slug。公開でなければ null
 */
public record PublicTeamRef(Long participantId, String displayName, String teamSlug) {
}
