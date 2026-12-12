package com.mannschaft.app.team.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 公開範囲変更の事前問い合わせの応答（CMP-261124-0159・F01.2 02「GET /teams/{slug}/visibility-change-preview」）。
 *
 * <p>公開範囲を変えた場合に外れる人数などを返す。副作用なし。{@code requiresConfirmation=false} のときは各数が 0。</p>
 */
@Schema(description = "公開範囲変更の事前問い合わせ")
public record TeamVisibilityChangePreviewResponse(
        @Schema(description = "現在の公開範囲", requiredMode = Schema.RequiredMode.REQUIRED)
        String currentVisibility,
        @Schema(description = "指定した公開範囲", requiredMode = Schema.RequiredMode.REQUIRED)
        String targetVisibility,
        @Schema(description = "現在がメンバー限定以外で指定がメンバー限定のとき true（人数 0 でも true）",
                requiredMode = Schema.RequiredMode.REQUIRED)
        boolean requiresConfirmation,
        @Schema(description = "外れる在籍サポーター数", requiredMode = Schema.RequiredMode.REQUIRED)
        int supportersToRemove,
        @Schema(description = "外れるゲスト数", requiredMode = Schema.RequiredMode.REQUIRED)
        int guestsToRemove,
        @Schema(description = "却下される PENDING のサポーター申請数", requiredMode = Schema.RequiredMode.REQUIRED)
        int pendingApplicationsToReject,
        @Schema(description = "無効化される未失効の SUPPORTER 招待トークン数", requiredMode = Schema.RequiredMode.REQUIRED)
        int supporterInviteTokensToRevoke,
        @Schema(description = "判定時点のチームの楽観ロック版。PATCH の version にそのまま使う",
                requiredMode = Schema.RequiredMode.REQUIRED)
        long version
) {
}
