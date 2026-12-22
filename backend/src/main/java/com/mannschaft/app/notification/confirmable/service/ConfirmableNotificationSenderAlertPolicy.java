package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;

import java.time.LocalDateTime;

/** 送信者アラートの猶予期間を判定する。 */
final class ConfirmableNotificationSenderAlertPolicy {

    private static final long SENDER_ALERT_GRACE_MINUTES = 5;

    private ConfirmableNotificationSenderAlertPolicy() {
    }

    static boolean isGracePeriodElapsed(ConfirmableNotificationEntity notification, LocalDateTime now) {
        LocalDateTime createdAt = notification.getCreatedAt();
        return createdAt != null && !createdAt.plusMinutes(SENDER_ALERT_GRACE_MINUTES).isAfter(now);
    }
}
