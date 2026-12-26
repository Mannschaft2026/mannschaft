package com.mannschaft.app.dashboard.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;

/**
 * F10.1.1 / P3b Wave2: チームパネル管理者レンズ「予約サマリ」の DTO
 * （{@code ADMIN_TEAM_RESERVATIONS}・設計書 02 §2.2①）。
 *
 * <p>当該チームの「承認待ち件数（status=PENDING）」と「本日の予約数（本日 JST に予約された
 * 有効予約＝CONFIRMED/PENDING）」を返す。組織スコープには予約 API が無いため本サマリは team 専用。</p>
 *
 * <p>予約を管理できない管理者（MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN など。{@code ReservationManageAccessGate#canManage}
 * が偽）には、両方の件数を null にして項目ごと出さない（CMP-261225-0240。業務アラートの {@code new_reservations} と同じ扱い）。</p>
 *
 * <p>JSON は snake_case（プロジェクト REST 規約・FE は camelCase へ変換）。</p>
 *
 * <p>設計書: docs/features/F10.1.1_team_org_admin_console/02_admin_lens_widgets.md §2.2①</p>
 */
@Builder
public record AdminReservationSummaryResponse(

        /** 承認待ち件数（status=PENDING）。P1 承認待ち集約の予約ドメインと同じ断面。 */
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED,
                description = "承認待ち件数（status=PENDING）。予約を管理できない人には省略する（CMP-261225-0240）")
        @JsonProperty("pending_count") @JsonInclude(JsonInclude.Include.NON_NULL) Long pendingCount,

        /** 本日の予約数（本日 JST に予約された CONFIRMED/PENDING の有効予約・キャンセル除く）。 */
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED,
                description = "本日の予約数（本日 JST に予約された CONFIRMED/PENDING）。予約を管理できない人には省略する（CMP-261225-0240）")
        @JsonProperty("today_count") @JsonInclude(JsonInclude.Include.NON_NULL) Long todayCount
) {
}
