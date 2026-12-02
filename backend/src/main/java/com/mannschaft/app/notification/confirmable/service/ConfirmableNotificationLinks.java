package com.mannschaft.app.notification.confirmable.service;

/**
 * F04.9 確認通知の画面 URL を 1 か所で組み立てる（CMP-261002-1602）。
 *
 * <p>受信者本人が 1 件を開く画面（FE {@code /confirmations/{id}}）の URL を、インボックス
 * （{@code ConfirmableInboxAdapter}・{@code NotificationInboxAdapter} の補完）で共通に使うための正本。
 * FE の要対応（{@code item_type=CONFIRMABLE}）も同じパスへ移る。</p>
 */
public final class ConfirmableNotificationLinks {

    private ConfirmableNotificationLinks() {
        // util
    }

    /**
     * 受信者本人向けの確認画面のパスを返す（例: {@code /confirmations/123}）。
     *
     * @param notificationId 確認通知ID（親）
     * @return 受信者向け確認画面のパス
     */
    public static String receiverPath(Long notificationId) {
        if (notificationId == null) {
            throw new IllegalArgumentException("notificationId は必須です");
        }
        return RECEIVER_PATH_PREFIX + notificationId;
    }

    /** 受信者向け確認画面のパスの接頭辞。 */
    private static final String RECEIVER_PATH_PREFIX = "/confirmations/";
}
