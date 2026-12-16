package com.mannschaft.app.social.event;

import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import java.util.List;

/**
 * フレンドチーム通知の送信イベント（F01.5 Phase 2 / CMP-261002-1603）。
 *
 * <p>{@code FriendNotificationService#sendFriendNotification} は業務トランザクションの内側で
 * 権限・フレンド関係を検証し、送信先チームの管理者ごとの配送要求を組み立てて本イベントを publish
 * するだけに留める。通知の作成・配信は {@code FriendNotificationSendListener}（{@code AFTER_COMMIT}）が
 * 宛先ごとに {@code NotificationDeliveryRunner#sendOne} を呼んで行う。</p>
 *
 * <p>件名・本文は送信者が入力した文字列そのもの（i18n 対象外）なので、組み立て済みの配送要求を積む。</p>
 *
 * @param sourceTeamId 送信元チームID
 * @param deliveryId   API 応答で返した配信ID（ログの突き合わせ用）
 * @param requests     宛先（送信先チームの ADMIN / DEPUTY_ADMIN）ごとの配送要求
 */
public record FriendNotificationSendEvent(
        Long sourceTeamId,
        String deliveryId,
        List<NotificationDeliveryRequest> requests) {
}
