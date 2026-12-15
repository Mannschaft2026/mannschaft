package com.mannschaft.app.notification.dto;

import java.time.Instant;

/**
 * 統合インボックス（F04.11）の NOTIFICATION ソースへ渡す、本人に見える通知 1 件の読み取り専用ビュー。
 *
 * <p>受信箱（inbox ドメイン）が通知の実体・Repository を直接読まないための投影（ドメイン間は ID 参照＋サービス経由。
 * CMP-261124-0159 PR-N で、読み出し時の親チーム上限（F00 §20.3.1）を通知ドメインの側で掛けるために設けた）。
 * {@code actionUrl} は確認通知の受信者向けの行き先の補完（{@code ConfirmableNotificationLinks#inboxActionUrl}）を済ませた値。</p>
 *
 * @param id         通知 ID
 * @param title      タイトル
 * @param body       本文
 * @param priority   優先度の名前（null 可）
 * @param read       既読か
 * @param scopeType  送り元スコープ種別の名前（null 可）
 * @param scopeId    送り元スコープ ID
 * @param sourceType ソース種別
 * @param sourceId   ソース ID
 * @param actionUrl  行き先 URL（補完済み）
 * @param createdAt  作成日時（通知の行の {@code created_at} を UTC オフセットで瞬間にしたもの。起きた瞬間は Instant で運ぶ）
 */
public record NotificationInboxItemView(
        Long id,
        String title,
        String body,
        String priority,
        boolean read,
        String scopeType,
        Long scopeId,
        String sourceType,
        Long sourceId,
        String actionUrl,
        Instant createdAt) {
}
