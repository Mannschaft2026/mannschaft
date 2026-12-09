package com.mannschaft.app.shift.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * シフト表のアーカイブ／アーカイブ解除を実行したときの影響件数（CMP-261203-1211 PR-2）。
 *
 * <p>件数は実行時と<b>同じ述語</b>で数える（ToDo ドメインの {@code ShiftScheduleTodoArchiveService}）。実行までの間に
 * 割当や枠の終了が変わればずれうる、確認画面向けの見込み値である。</p>
 *
 * @param action          照会した操作（{@code ARCHIVE} / {@code UNARCHIVE}）
 * @param todoCancelCount アーカイブで取り消される ToDo の件数（{@code ARCHIVE} のときだけ非 0）
 * @param todoReopenCount アーカイブ解除で OPEN に戻る ToDo の件数（{@code UNARCHIVE} のときだけ非 0）
 */
@Schema(name = "ShiftStatusImpactResponse", description = "シフト表のアーカイブ／アーカイブ解除の影響件数（実行時と同じ述語で数えた見込み値）")
public record ShiftStatusImpactResponse(
        @Schema(description = "照会した操作", allowableValues = {"ARCHIVE", "UNARCHIVE"}) String action,
        @Schema(description = "アーカイブで取り消される ToDo の件数") int todoCancelCount,
        @Schema(description = "アーカイブ解除で OPEN に戻る ToDo の件数") int todoReopenCount) {
}
