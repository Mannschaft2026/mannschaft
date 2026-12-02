package com.mannschaft.app.notification.confirmable.service;

/**
 * F04.9 確認通知の画面 URL を 1 か所で組み立てる（CMP-261002-1602）。
 *
 * <p>受信者本人が 1 件を開く画面（FE {@code /confirmations/{id}}）の URL を、インボックス・要対応・
 * 通知の補完で共通に使うための正本。</p>
 *
 * <p><b>試練（red 先行）</b>: 本体は出陣で実装する。現段階は未実装のため
 * {@link UnsupportedOperationException} を投げる。</p>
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
        throw new UnsupportedOperationException(
                "未実装: ConfirmableNotificationLinks.receiverPath（CMP-261002-1602 試練）");
    }
}
