package com.mannschaft.app.parking.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.service.NotificationHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class ParkingApplicationNotificationListener {

    private final NotificationHelper notificationHelper;
    private final MessageSource messages;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "確定した駐車区画申請の結果を本人に知らせる。再生されない確定イベントのため常時配送する。")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDecided(ParkingApplicationDecidedEvent event) {
        NotificationType type = switch (event.outcome()) {
            case APPROVED -> NotificationType.PARKING_APPLICATION_APPROVED;
            case REJECTED -> NotificationType.PARKING_APPLICATION_REJECTED;
            case LOTTERY_WON, LOTTERY_LOST -> NotificationType.PARKING_LOTTERY_RESULT;
        };
        String titleKey = switch (event.outcome()) {
            case APPROVED -> "notification.parking.approved.title";
            case REJECTED -> "notification.parking.rejected.title";
            case LOTTERY_WON -> "notification.parking.lotteryWon.title";
            case LOTTERY_LOST -> "notification.parking.lotteryLost.title";
        };
        try {
            notificationHelper.notifyAllLocalized(List.of(event.userId()), type.name(), type.getSourceType(),
                    event.applicationId(), NotificationScopeType.valueOf(event.scopeType()), event.scopeId(),
                    null, event.actorId(), (userId, locale) -> new NotificationHelper.LocalizedMessage(
                            messages.getMessage(titleKey, null, locale),
                            messages.getMessage("notification.parking.result.body", null, locale)));
        } catch (RuntimeException e) {
            log.error("駐車区画申請の結果通知に失敗しました: applicationId={}, outcome={}",
                    event.applicationId(), event.outcome(), e);
        }
    }
}
