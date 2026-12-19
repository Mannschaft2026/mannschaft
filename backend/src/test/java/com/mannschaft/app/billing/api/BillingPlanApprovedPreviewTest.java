package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPlanChangeGateway.PlanChangeQuote;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** 承認後の再見積りで金額・期間・明細の変化を取り逃さない。 */
class BillingPlanApprovedPreviewTest {
    @Test
    void 全項目が同じ再見積りだけを受け入れる() {
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        Instant end = now.plusSeconds(3600);
        var line = new InvoicePreviewLine("jpy", 777L, 707L, 1L,
                now.getEpochSecond(), end.getEpochSecond(), true, "subscription", "price_new", "Upgrade");
        var next = new FutureInvoicePreview("jpy", 3300L, 3000L, 300L,
                now.getEpochSecond(), end.getEpochSecond(), List.of(line));
        UUID id = UUID.randomUUID();
        var approved = new BillingPlanApprovalService.Details(id, id, 1L, "BASIC", "FULL", id, id,
                "price_new", 1200L, 3300L, 777L, "JPY", 707L, 70L, null, null, now, end, List.of(line), next,
                "{}", id, now, end, now, 1, 42L, id, "cus_example", "sub_example", "pm_example", "visa", "0042");
        var same = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now, List.of(line), next);
        // 最上位の invoice period_end は Stripe の照会時刻で進む。明細期間は不変。
        var advancedTopPeriod = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now,
                end.plusSeconds(4), now, List.of(line), next);
        var changedAmount = new PlanChangeQuote("jpy", 778L, 708L, 70L, null, null, now, end, now, List.of(line), next);
        var changedItem = new InvoicePreviewLine("jpy", 777L, 707L, 1L,
                now.getEpochSecond(), end.getEpochSecond(), true, "subscription", "price_other", "Upgrade");
        var changedLines = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now, List.of(changedItem), next);
        var alteredNext = new FutureInvoicePreview("jpy", 3400L, 3100L, 300L,
                now.getEpochSecond(), end.getEpochSecond(), List.of(line));
        var changedNext = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now, List.of(line), alteredNext);
        var changedDate = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now.plusSeconds(1), List.of(line), next);
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, same)).isTrue();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, advancedTopPeriod)).isTrue();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedAmount)).isFalse();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedLines)).isFalse();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedDate)).isFalse();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedNext)).isFalse();
    }
}
