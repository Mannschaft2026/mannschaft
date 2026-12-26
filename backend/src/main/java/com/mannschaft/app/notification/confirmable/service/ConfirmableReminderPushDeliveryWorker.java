package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.batch.BatchEndpointExempt;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.confirmable.dto.MyConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.service.ConfirmableReminderPushDeliveryRepository.Claim;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.entity.PushSubscriptionEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationDispatchService.ReminderPushNotification;
import com.mannschaft.app.notification.service.NotificationDispatchService.ReminderPushSubscription;
import com.mannschaft.app.notification.service.WebPushService.PushAttempt;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** 確認通知の自動リマインドを、購読単位で復旧後も送信する。HTTP 実行中は DB トランザクションを保持しない。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmableReminderPushDeliveryWorker {

    private static final int MAX_ATTEMPTS = 10;
    private static final Duration MIN_SEND_LEASE = Duration.ofSeconds(12);
    private static final Duration MAX_BACKOFF = Duration.ofHours(1);
    private static final Duration POLL_BUDGET = Duration.ofSeconds(30);

    private final ConfirmableReminderPushDeliveryRepository deliveries;
    private final NotificationRepository notifications;
    private final PushSubscriptionRepository subscriptions;
    private final MyConfirmableNotificationReader recipientReader;
    private final NotificationDispatchService dispatch;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final AtomicBoolean running = new AtomicBoolean();

    /**
     * 5秒ごとに配信予約を確認する。空振りの履歴を増やさず、配信結果は予約の状態と
     * メトリクスから確認する。複数インスタンスはスケジュールロックと予約行の世代で調停する。
     */
    @Scheduled(fixedDelay = 5_000)
    @SchedulerLock(name = "confirmableReminderPushDelivery", lockAtMostFor = "PT1M", lockAtLeastFor = "PT5S")
    @Async("notification-fanout-pool")
    @BatchEndpointExempt("5秒間隔の配信ポーラー。予約行に進捗・失敗を記録する")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "再起動後も確定済みの予約を処理する。対象スコープの可否は送信直前に判定する")
    public void poll() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            long startedAt = System.nanoTime();
            while (!Thread.currentThread().isInterrupted() && System.nanoTime() - startedAt < POLL_BUDGET.toNanos()) {
                var claim = deliveries.claimNext(clock.instant());
                if (claim.isEmpty()) {
                    return;
                }
                process(claim.get());
            }
            metrics.counter("mannschaft.notification.reminder.push.poll_budget_reached").increment();
        } finally {
            running.set(false);
        }
    }

    /**
     * 期限切れと保持期限超過の予約を小分けに整理する。毎分の空振りを実行履歴には載せず、
     * 失効は予約の終了理由で確認する。スケジュールロックで同時実行を抑え、状態条件で再実行に備える。
     */
    @Scheduled(fixedDelay = 60_000)
    @SchedulerLock(name = "confirmableReminderPushSweep", lockAtMostFor = "PT3M", lockAtLeastFor = "PT50S")
    @BatchEndpointExempt("プッシュ配信予約の期限切れと保持期限を処理する内部バッチ")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "配信終了後にグローバルな予約を保持期限で削除する")
    public void sweep() {
        deliveries.sweep(clock.instant());
    }

    void process(Claim claim) {
        try {
            sendIfEligible(claim);
        } catch (RuntimeException failure) {
            // 予約・認可情報の一時障害で送出を続行しない。DB 障害の場合は取得期限後にも回収できる。
            log.warn("リマインドプッシュの処理失敗: deliveryId={}, errorType={}",
                    claim.id(), failure.getClass().getSimpleName());
            try {
                retry(claim, clock.instant(), null, "PROCESSING");
            } catch (RuntimeException markFailure) {
                log.error("リマインドプッシュの結果記録失敗: deliveryId={}, errorType={}",
                        claim.id(), markFailure.getClass().getSimpleName());
            }
        }
    }

    private void sendIfEligible(Claim claim) {
        NotificationEntity notification = notifications.findById(claim.notificationId()).orElse(null);
        if (!isReminder(notification)) {
            deliveries.markSkipped(claim, clock.instant(), "INELIGIBLE");
            return;
        }

        MyConfirmableNotificationResponse recipient;
        try {
            recipient = recipientReader.read(notification.getSourceId(), notification.getUserId());
        } catch (BusinessException denied) {
            if (denied.getErrorCode() != ConfirmableNotificationErrorCode.NOT_FOUND
                    && denied.getErrorCode() != FeatureGateErrorCode.FEATURE_GATE_001) {
                throw denied;
            }
            deliveries.markSkipped(claim, clock.instant(), "INELIGIBLE");
            return;
        }
        if (!isActiveRecipient(notification, recipient, clock.instant())) {
            deliveries.markSkipped(claim, clock.instant(), "INELIGIBLE");
            return;
        }

        PushSubscriptionEntity subscription = subscriptions.findById(claim.subscriptionId()).orElse(null);
        if (subscription == null || !Objects.equals(subscription.getUserId(), notification.getUserId())) {
            deliveries.markSkipped(claim, clock.instant(), "SUBSCRIPTION");
            return;
        }

        Instant now = clock.instant();
        if (!now.isBefore(claim.expiresAt()) || now.plus(MIN_SEND_LEASE).isAfter(claim.leaseUntil())
                || !deliveries.isClaimActive(claim, now)) {
            return;
        }

        // 既読と未読のどちらへの変更も、レプリカの過去値では終了を決めない。
        // 認可・購読の照合後、HTTP の直前にプライマリで現在値を確かめる。
        if (!deliveries.isEligibleOnPrimary(claim, now)) {
            deliveries.markSkipped(claim, clock.instant(), "INELIGIBLE");
            return;
        }
        Instant beforeSend = clock.instant();
        if (!beforeSend.isBefore(claim.expiresAt()) || beforeSend.plus(MIN_SEND_LEASE).isAfter(claim.leaseUntil())
                || !isActiveRecipient(notification, recipient, beforeSend)) {
            return;
        }
        PushAttempt result = dispatch.sendReminderPushOnce(
                ReminderPushNotification.from(notification), ReminderPushSubscription.from(subscription));
        recordResult(claim, result, clock.instant());
    }

    private static boolean isReminder(NotificationEntity notification) {
        return notification != null && notification.getUserId() != null && notification.getSourceId() != null
                && "CONFIRMABLE_NOTIFICATION".equals(notification.getSourceType())
                && ("CONFIRMABLE_NOTIFICATION_REMINDER_1".equals(notification.getNotificationType())
                || "CONFIRMABLE_NOTIFICATION_REMINDER_2".equals(notification.getNotificationType()));
    }

    private static boolean isActiveRecipient(NotificationEntity notification,
                                             MyConfirmableNotificationResponse recipient, Instant now) {
        return recipient.getStatus() == ConfirmableNotificationStatus.ACTIVE
                && Boolean.FALSE.equals(recipient.getIsConfirmed())
                && Objects.equals(recipient.getId(), notification.getSourceId())
                && Objects.equals(recipient.getScopeId(), notification.getScopeId())
                && notification.getScopeType() != null && recipient.getScopeType() != null
                && (recipient.getScopeType() == ScopeType.PLATFORM
                ? notification.getScopeType() == NotificationScopeType.SYSTEM
                : notification.getScopeType().name().equals(recipient.getScopeType().name()))
                && (recipient.getDeadlineAt() == null || now.isBefore(recipient.getDeadlineAt().toInstant()));
    }

    private void recordResult(Claim claim, PushAttempt result, Instant now) {
        metrics.counter("mannschaft.notification.reminder.push.attempt", "status", result.status().name()).increment();
        switch (result.status()) {
            case ACCEPTED -> deliveries.markSent(claim, now);
            case RETRYABLE -> retry(claim, now, result.retryAfter(), "TRANSIENT");
            case EXPIRED_SUBSCRIPTION -> deliveries.markSkipped(claim, now, "SUBSCRIPTION");
            case PERMANENT_FAILURE -> {
                deliveries.markFailed(claim, now, "PROVIDER");
                log.warn("リマインドプッシュの恒久失敗: deliveryId={}", claim.id());
            }
        }
    }

    private void retry(Claim claim, Instant now, Duration retryAfter, String code) {
        if (claim.attemptCount() + 1 >= MAX_ATTEMPTS) {
            deliveries.markFailed(claim, now, code);
            log.warn("リマインドプッシュの再送上限: deliveryId={}", claim.id());
            return;
        }
        Duration backoff = Duration.ofSeconds(30L << claim.attemptCount());
        if (backoff.compareTo(MAX_BACKOFF) > 0) {
            backoff = MAX_BACKOFF;
        }
        Duration delay = retryAfter != null && retryAfter.compareTo(backoff) > 0 ? retryAfter : backoff;
        if (delay.compareTo(Duration.between(now, claim.expiresAt())) >= 0) {
            deliveries.markFailed(claim, now, "EXPIRED");
            return;
        }
        deliveries.reschedule(claim, now, now.plus(delay), code);
    }
}
