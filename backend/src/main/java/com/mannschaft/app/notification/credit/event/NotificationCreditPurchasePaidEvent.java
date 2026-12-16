package com.mannschaft.app.notification.credit.event;

import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 通知プリペイドクレジット購入の入金が確定したことを表すドメインイベント（F08.12 §5.2）。
 *
 * <p>ドメイン境界を越えるため<b>ID 参照と発生時刻だけを載せる</b>（設計原則 1・5）。</p>
 *
 * @param purchaseId 入金確定した購入記録の ID
 * @param organizationId 購入した組織の ID
 * @param occurredAtInstant 入金確定時刻
 */
public record NotificationCreditPurchasePaidEvent(Long purchaseId, Long organizationId,
                                                  Instant occurredAtInstant) implements ReliableEvent {
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
