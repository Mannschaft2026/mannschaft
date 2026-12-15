package com.mannschaft.app.notification.credit.event;

/**
 * 通知クレジットの上限到達（無料枠とクレジット残高を使い切り、猶予期間 72 時間が始まった）の通知配送要求イベント
 * （戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3「上限到達で送信停止の旨を知らせる」）。
 *
 * <p>{@code NotificationCreditService#consume} が猶予期間を開始した業務トランザクションの内側で publish し、
 * {@link NotificationCreditFreeQuotaAlertListener#onNotificationCreditQuotaReached} が {@code AFTER_COMMIT} で受け取る。
 * 猶予期間の開始（{@code grace_period_start_at} が null から値になる）は猶予期間ごとに 1 回しか起きないため、
 * 通知も 1 回だけになる（月次リセットで猶予期間が解けるまで再発行しない）。</p>
 *
 * @param organizationId 対象組織 ID（受信者解決キー・通知の {@code sourceId} 兼 {@code scopeId}）
 */
public record NotificationCreditQuotaReachedEvent(Long organizationId) {
}
