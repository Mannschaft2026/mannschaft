package com.mannschaft.app.safetycheck.event;

import java.util.List;

/**
 * 安否確認の発動・リマインドの通知イベント（CMP-261225-1334）。
 *
 * <p>業務トランザクションの内側では本イベントを publish するだけに留め、文面・言語・リンク先の組み立てと配送は
 * {@link SafetyCheckNotificationListener}（{@code AFTER_COMMIT}）が行う（Issue #2834 / CMP-056）。</p>
 *
 * @param kind             発動かリマインドか
 * @param safetyCheckId    安否確認 ID
 * @param title            安否確認のタイトル（発動者が入力した文字列）
 * @param drill            訓練か
 * @param scopeType        スコープ種別名（TEAM / ORGANIZATION）
 * @param scopeId          スコープ ID
 * @param actorUserId      発動・リマインドを操作した管理者（宛先ではない）
 * @param recipientUserIds 宛先（発動は対象者全員、リマインドは未回答の対象者）
 */
public record SafetyCheckNotificationEvent(
        SafetyCheckNotificationKind kind,
        Long safetyCheckId,
        String title,
        boolean drill,
        String scopeType,
        Long scopeId,
        Long actorUserId,
        List<Long> recipientUserIds) {

    public SafetyCheckNotificationEvent {
        recipientUserIds = List.copyOf(recipientUserIds);
    }
}
