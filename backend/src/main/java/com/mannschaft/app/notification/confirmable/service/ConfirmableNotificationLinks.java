package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.notification.entity.NotificationEntity;

import java.util.List;

/**
 * F04.9 確認通知の画面 URL を 1 か所で組み立てる（CMP-261002-1602）。
 *
 * <p>受信者本人が 1 件を開く画面（FE {@code /confirmations/{id}}）の URL を、インボックス
 * （{@code ConfirmableInboxAdapter}・{@code NotificationInboxAdapter} の補完）で共通に使うための正本。
 * FE の要対応（{@code item_type=CONFIRMABLE}）も同じパスへ移る。</p>
 *
 * <p>あわせて、配信・リマインドで<b>受信者</b>へ作る通知テーブルの行のソース種別・通知種別の正本も置く
 * （確認時の既読化・脱退時の削除・インボックスの行き先の補完で共有する）。</p>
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

    /** 配信・リマインドで作る通知テーブルの行のソース種別（{@code ConfirmableFanoutChunkSink} 等と同じ値）。 */
    public static final String APP_NOTIFICATION_SOURCE_TYPE = "CONFIRMABLE_NOTIFICATION";

    /**
     * 受信者へ作る通知の種別（配信・同期送信・ペナルティ適用の同期送信・手動リマインド・自動リマインド 1/2 回目）。
     * 送信者向けの未確認アラート（{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）は送信者への知らせなので含めない。
     */
    public static final List<String> RECIPIENT_NOTIFICATION_TYPES = List.of(
            "CONFIRMABLE_NOTIFICATION",
            "RECRUITMENT_PENALTY_APPLIED",
            "CONFIRMABLE_NOTIFICATION_REMINDER",
            "CONFIRMABLE_NOTIFICATION_REMINDER_1",
            "CONFIRMABLE_NOTIFICATION_REMINDER_2");

    /**
     * 受信者へ作る通知の種別か（{@link #RECIPIENT_NOTIFICATION_TYPES} に含まれるか）。
     *
     * @param notificationType 通知種別
     * @return 受信者向けなら true（null・送信者アラートは false）
     */
    public static boolean isRecipientNotificationType(String notificationType) {
        return notificationType != null && RECIPIENT_NOTIFICATION_TYPES.contains(notificationType);
    }

    /**
     * インボックスに出す通知テーブルの行の行き先（CMP-261002-1602）。
     *
     * <p>確認通知の配信・リマインドで受信者へ作られた行（{@link #APP_NOTIFICATION_SOURCE_TYPE}・受信者向けの種別）で
     * actionUrl が空なら、受信者本人の確認画面（{@link #receiverPath}）で補う。送信者向けの未確認アラート
     * （{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）・その他の通知は手を加えない（送信者は受信者ではないため、
     * 確認画面は 404 になる）。</p>
     *
     * @param notification 通知テーブルの行
     * @return 行き先（補えなければ元の actionUrl のまま）
     */
    public static String inboxActionUrl(NotificationEntity notification) {
        return inboxActionUrl(notification.getActionUrl(), notification.getSourceType(), notification.getSourceId(),
                notification.getNotificationType());
    }

    /**
     * {@link #inboxActionUrl(NotificationEntity)} の本体（値で受け取る）。
     *
     * @param actionUrl        通知の actionUrl
     * @param sourceType       通知のソース種別
     * @param sourceId         通知のソースID（確認通知なら親id）
     * @param notificationType 通知の種別
     * @return 行き先（補えなければ actionUrl のまま）
     */
    public static String inboxActionUrl(String actionUrl, String sourceType, Long sourceId, String notificationType) {
        if ((actionUrl == null || actionUrl.isBlank())
                && APP_NOTIFICATION_SOURCE_TYPE.equals(sourceType)
                && sourceId != null
                && isRecipientNotificationType(notificationType)) {
            return receiverPath(sourceId);
        }
        return actionUrl;
    }

    /** 受信者向け確認画面のパスの接頭辞。 */
    private static final String RECEIVER_PATH_PREFIX = "/confirmations/";
}
