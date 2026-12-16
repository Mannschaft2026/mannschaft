package com.mannschaft.app.notification.credit.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.State;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRegistrationRepository;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import com.mannschaft.app.notification.credit.service.SavedCardDetachGateway;
import com.mannschaft.app.notification.credit.service.SavedCardDetachTransactions;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 失効した保存カードを、利用停止のコミット後に Stripe から取り外す。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SavedCardDetachBatch {

    private static final int BATCH_SIZE = 25;
    private static final Duration RUN_BUDGET = Duration.ofSeconds(45);

    private final SavedCardRepository cards;
    private final SavedCardRegistrationRepository registrations;
    private final SavedCardDetachTransactions transactions;
    private final SavedCardDetachGateway gateway;
    private final NotificationCreditPurchaseRepository purchases;
    private final StripeNotificationCreditPaymentIntents paymentIntents;
    private final Clock clock;

    @Scheduled(cron = "0 * * * * *")
    @SchedulerLock(name = "notificationCreditSavedCardDetach", lockAtMostFor = "PT3M", lockAtLeastFor = "PT30S")
    @BatchEndpoint(name = "notification-credit-saved-card-detach", description = "利用停止した通知クレジットの保存カードを Stripe から取り外す")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "利用停止した保存カードが Stripe で再使用できる状態を解消する")
    public void runBatch() {
        var now = clock.instant();
        var until = now.plus(RUN_BUDGET);
        var firstPage = PageRequests.of(0, BATCH_SIZE, BATCH_SIZE);
        for (UUID cardId : registrations.findExpiredRegistrationCardIds(now, State.REGISTERING, firstPage)) {
            if (!clock.instant().isBefore(until)) {
                return;
            }
            try {
                transactions.revokeExpiredRegistration(cardId, now);
            } catch (RuntimeException e) {
                log.warn("期限切れカード登録の失効を再試行します: cardId={}, errorType={}", cardId, e.getClass().getSimpleName());
            }
        }
        for (UUID cardId : cards.findDueDetachIds(now, firstPage)) {
            if (!clock.instant().isBefore(until)) {
                break;
            }
            try {
                runOne(cardId);
            } catch (RuntimeException e) {
                // Stripe 応答にはカードの情報が含まれ得るため、ローカル識別子と例外型だけ残す。
                log.warn("保存カードの取り外しを再試行します: cardId={}, errorType={}", cardId, e.getClass().getSimpleName());
            }
        }
    }

    private void runOne(UUID cardId) {
        transactions.claim(cardId, clock.instant()).ifPresent(claim -> {
            purchases.findPendingPaymentIntentIdsForSavedCard(cardId).forEach(paymentIntents::cancelIfUnsettled);
            // lease ごとにキーを変え、Stripe が保持している前の試行の失敗結果を再利用しない。
            var key = "notification-credit-saved-card-detach:" + cardId + ":" + claim.leaseUntil();
            gateway.detach(claim.stripePaymentMethodId(), claim.stripeCustomerId(), key);
            transactions.complete(claim, Instant.now(clock));
        });
    }
}
