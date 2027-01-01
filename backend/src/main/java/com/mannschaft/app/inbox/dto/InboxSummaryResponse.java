package com.mannschaft.app.inbox.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * F04.11 統合通知インボックス：件数サマリレスポンス DTO（タブ/バッジ用）。
 *
 * <p>状態別・緊急度別・種類別の件数。設計書: 02_api_design.md §3.2。</p>
 *
 * <p>すべての項目は常に返る（マップは空でも {@code {}}）ため OpenAPI 上も必須とする。</p>
 *
 * @param byState      状態別件数（UNREAD/READ/SNOOZED/ARCHIVED。0 件の状態はキーが無い）
 * @param byPriority   緊急度別件数（URGENT/HIGH/NORMAL/LOW）
 * @param bySourceType 種類別件数（NOTIFICATION/ANNOUNCEMENT/MENTION/CONFIRMABLE/TODO_DUE）
 * @param truncated    読み込みの上限に達し、全件の件数ではないか（CMP-270101-0901）
 */
public record InboxSummaryResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> byState,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> byPriority,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> bySourceType,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean truncated
) {
}
