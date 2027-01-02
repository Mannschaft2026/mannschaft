package com.mannschaft.app.notification.dto;

import java.time.Instant;

/**
 * 統合インボックス（F04.11）の 1 段目（全件の判定）へ渡す、本人に見える通知 1 件の判定用の投影（CMP-270101-0901）。
 * 題名・本文は持たない（表示する分だけ {@link NotificationInboxItemView} で読む）。
 *
 * @param id           通知 ID
 * @param priority     優先度の名前（null 可）
 * @param read         既読か
 * @param scopeType    送り元スコープ種別の名前（null 可）
 * @param scopeId      送り元スコープ ID
 * @param sourceType   ソース種別
 * @param sourceId     ソース ID
 * @param hasActionUrl 行き先 URL（確認通知の受信者向けの補完を済ませた値）が空でないか
 * @param createdAt    作成日時（{@link NotificationInboxItemView#createdAt()} と同じ表し方）
 */
public record NotificationInboxRowView(
        Long id,
        String priority,
        boolean read,
        String scopeType,
        Long scopeId,
        String sourceType,
        Long sourceId,
        boolean hasActionUrl,
        Instant createdAt) {
}
