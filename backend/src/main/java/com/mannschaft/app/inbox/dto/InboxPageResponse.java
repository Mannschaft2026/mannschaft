package com.mannschaft.app.inbox.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * F04.11 統合通知インボックス：一覧レスポンス DTO。
 *
 * <p>見える項目すべてを判定してから 1 ページ分を切り出す（CMP-270101-0901）。{@code totalEstimated} は畳み込み・絞り込み後の
 * 件数で、{@code truncated} が false なら正確な総件数（フィールド名は互換のため変えていない）。
 * 設計書: 02_api_design.md §3.1 / 03_business_logic.md §4。</p>
 *
 * @param items          インボックス項目一覧
 * @param page           ページ番号（0 始まり）
 * @param size           ページサイズ
 * @param totalEstimated 総件数（畳み込み・絞り込み後）
 * @param hasMore        次ページの有無
 * @param truncated      読み込みの上限に達し、全件ではないか（true なら古い項目の一部が含まれていない）
 */
public record InboxPageResponse(
        List<InboxItemDto> items,
        int page,
        int size,
        long totalEstimated,
        boolean hasMore,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean truncated
) {
}
