package com.mannschaft.app.billing;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class BillingHandoverFirstPaymentBatch {
    private static final int PAGE_SIZE = 20;
    private static final int MAX_PAGES = 10;
    private static final List<PayerHandoverStatus> PENDING =
            List.of(PayerHandoverStatus.ACCEPTED, PayerHandoverStatus.SWITCHING);

    private final BillingPayerHandoverRequestRepository handovers;
    private final BillingHandoverFirstPayment service;
    private final Clock clock;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_BILLING_PAYMENT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "専用顧客の契約切替と初回請求の処理は決済機能の稼働時に行う")
    @BatchEndpoint(name = "billing-handover-first-payment", description = "引継ぎ初回請求と七日間の猶予期限を照合する")
    @Scheduled(cron = "${mannschaft.billing.payer-handover.first-payment-cron:0 */5 * * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(name = "billing_handover_first_payment", lockAtMostFor = "PT15M", lockAtLeastFor = "PT30S")
    public void reconcileFirstPayments() {
        var now = clock.instant();
        var after = new UUID(0, 0);
        for (int page = 0; page < MAX_PAGES; page++) {
            var ids = handovers.findFirstPaymentWork(PENDING, after, now, now.minus(7, ChronoUnit.DAYS),
                    BillingHandoverFirstPaymentAttempt.Outcome.AWAITING_PAYMENT,
                    BillingHandoverFirstPaymentAttempt.Outcome.DECLINED, PageRequest.of(0, PAGE_SIZE));
            for (UUID id : ids) {
                try {
                    service.advance(id);
                } catch (RuntimeException failure) {
                    log.warn("引継ぎ初回請求の照合は次回に継続します handoverRequestId={}", id, failure);
                }
            }
            if (ids.size() < PAGE_SIZE) return;
            after = ids.getLast();
        }
    }
}
