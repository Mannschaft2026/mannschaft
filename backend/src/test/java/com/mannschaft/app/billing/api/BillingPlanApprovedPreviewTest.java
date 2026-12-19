package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPlanChangeGateway.PlanChangeQuote;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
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
        UUID id = UUID.randomUUID();
        var approved = new BillingPlanApprovalService.Details(id, id, 1L, "BASIC", "FULL", id, id,
                "price_new", 1200L, 3300L, 777L, "JPY", 707L, 70L, null, null, now, end, List.of(line),
                "{}", id, now, end, now, 1, 42L, id, "cus_example", "sub_example");
        var same = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now, List.of(line));
        var changedAmount = new PlanChangeQuote("jpy", 778L, 708L, 70L, null, null, now, end, now, List.of(line));
        var changedItem = new InvoicePreviewLine("jpy", 777L, 707L, 1L,
                now.getEpochSecond(), end.getEpochSecond(), true, "subscription", "price_other", "Upgrade");
        var changedLines = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now, List.of(changedItem));
        var changedDate = new PlanChangeQuote("jpy", 777L, 707L, 70L, null, null, now, end, now.plusSeconds(1), List.of(line));
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, same)).isTrue();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedAmount)).isFalse();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedLines)).isFalse();
        assertThat(BillingPlanChangeService.matchesApprovedPreview(approved, changedDate)).isFalse();
    }
}
