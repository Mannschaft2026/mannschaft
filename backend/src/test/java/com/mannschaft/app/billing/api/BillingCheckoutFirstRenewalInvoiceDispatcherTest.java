package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingSubscriptionWebhookService;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingSubscriptionWebhookEventInfo;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingCheckoutFirstRenewalInvoiceDispatcherTest {
    private static final UUID ATTEMPT_ID = UUID.fromString("3b7ea8dc-bc6d-4aac-a664-9c1cefc68101");
    private static final UUID CONTRACT_ID = UUID.fromString("3b7ea8dc-bc6d-4aac-a664-9c1cefc68102");
    private static final String SIGNATURE = "signature";
    private static final String METADATA =
            "\"billingCheckoutAttemptId\": \"" + ATTEMPT_ID + "\", \"billingContractId\": \"" + CONTRACT_ID + "\"";

    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final BillingCheckoutAttemptRepository attempts = mock(BillingCheckoutAttemptRepository.class);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final BillingSubscriptionWebhookService billing = mock(BillingSubscriptionWebhookService.class);
    private final StripeInvoiceRetriever invoices = mock(StripeInvoiceRetriever.class);
    private final BillingCheckoutScheduleFlow schedules = mock(BillingCheckoutScheduleFlow.class);
    private final BillingCheckoutFirstRenewalInvoiceDispatcher dispatcher =
            new BillingCheckoutFirstRenewalInvoiceDispatcher(stripe, attempts, contracts, billing, invoices, new ObjectMapper(), schedules);

    @Test
    void 先着なら処理を確定せず紐付け後の同じイベントだけを既存処理へ渡す() {
        String payload = paidInvoice("subscription_create", METADATA);
        var event = signed(payload);
        var attempt = registeredAttempt();

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(billing);

        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");
        var contract = mock(BillingContractEntity.class);
        when(contracts.findByIdAndDeletedAtIsNull(CONTRACT_ID)).thenReturn(Optional.of(contract));
        when(contract.getPspSubscriptionRef()).thenReturn("sub_renewal");
        when(contract.getPspCustomerRef()).thenReturn("cus_billing");
        InvoiceView official = invoice();
        when(invoices.retrieve("in_first_paid")).thenReturn(Optional.of(official));
        when(billing.handleApprovedFirstRenewal(payload, event, official, CONTRACT_ID, "sub_renewal", START, END))
                .thenReturn(true);

        assertThat(dispatcher.handle(payload, SIGNATURE)).isTrue();
        verify(billing).handleApprovedFirstRenewal(payload, event, official, CONTRACT_ID, "sub_renewal", START, END);
    }

    @Test
    void Basilの最初の請求が先着したら汎用請求へ渡さず再送を求める() {
        String payload = basilPaidInvoice();
        when(stripe.constructBillingSubscriptionEvent(payload, SIGNATURE)).thenReturn(
                new BillingSubscriptionWebhookEventInfo(
                        "evt_first_paid", "invoice.paid", false, null, null, null, null, null, null));
        registeredAttempt();

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(billing);
    }

    @Test
    void Basilの紐付け後は正本の明細期間で同じ請求を投影する() {
        String payload = basilPaidInvoice();
        var event = new BillingSubscriptionWebhookEventInfo("evt_first_paid", "invoice.paid", false,
                null, null, null, null, null, null);
        when(stripe.constructBillingSubscriptionEvent(payload, SIGNATURE)).thenReturn(event);
        var attempt = registeredAttempt();
        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");
        var contract = mock(BillingContractEntity.class);
        when(contracts.findByIdAndDeletedAtIsNull(CONTRACT_ID)).thenReturn(Optional.of(contract));
        when(contract.getPspSubscriptionRef()).thenReturn("sub_renewal");
        when(contract.getPspCustomerRef()).thenReturn("cus_billing");
        InvoiceView official = invoice();
        when(invoices.retrieve("in_first_paid")).thenReturn(Optional.of(official));
        when(billing.handleApprovedFirstRenewal(payload, event, official, CONTRACT_ID, "sub_renewal", START, END))
                .thenReturn(true);

        assertThat(dispatcher.handle(payload, SIGNATURE)).isTrue();
        verify(billing).handleApprovedFirstRenewal(payload, event, official, CONTRACT_ID, "sub_renewal", START, END);
    }

    @Test
    void Stripe正本の額税価格または期間が異なる場合は投影しない() {
        String payload = basilPaidInvoice();
        signed(payload);
        var attempt = registeredAttempt();
        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");
        var contract = mock(BillingContractEntity.class);
        when(contracts.findByIdAndDeletedAtIsNull(CONTRACT_ID)).thenReturn(Optional.of(contract));
        when(contract.getPspSubscriptionRef()).thenReturn("sub_renewal");
        when(contract.getPspCustomerRef()).thenReturn("cus_billing");
        for (var bad : List.of(
                line(3301, 300, "price_monthly", START, END),
                line(3300, 299, "price_monthly", START, END),
                line(3300, 300, "price_other", START, END),
                line(3300, 300, "price_monthly", START, END - 1))) {
            var mismatched = invoiceWith(bad);
            when(invoices.retrieve("in_first_paid")).thenReturn(Optional.of(mismatched));
            assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                    .isInstanceOf(StripeWebhookRetryableException.class);
        }
        verifyNoInteractions(billing);
    }

    @Test
    void Basilの親種別が矛盾した場合は他の請求に委ねない() {
        String payload = basilPaidInvoice().replace("\"type\": \"subscription_details\"", "\"type\": \"other\"");
        signed(payload);
        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(attempts, contracts, billing);
    }

    @Test
    void 契約のSubscriptionが試行と異なるときは既存処理へ渡さない() {
        String payload = paidInvoice("subscription_create", METADATA);
        signed(payload);
        var attempt = registeredAttempt();
        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");
        var contract = mock(BillingContractEntity.class);
        when(contracts.findByIdAndDeletedAtIsNull(CONTRACT_ID)).thenReturn(Optional.of(contract));
        when(contract.getPspSubscriptionRef()).thenReturn("sub_other");

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(billing);
    }

    @Test
    void 旧契約の初回請求は呼び出し元に委ねる() {
        String legacy = paidInvoice("subscription_create", "");
        signed(legacy);

        assertThat(dispatcher.handle(legacy, SIGNATURE)).isFalse();
        verifyNoInteractions(attempts, contracts, billing, schedules);
    }

    @Test
    void 現行入金の署名から継続予約の再照合を求める() {
        String cycle = paidInvoice("subscription_cycle", METADATA);
        signed(cycle);
        var attempt = registeredAttempt();
        when(attempt.getStatus()).thenReturn(BillingCheckoutAttemptStatus.SCHEDULE_CREATING);

        assertThat(dispatcher.handle(cycle, SIGNATURE)).isTrue();
        verify(schedules).recoverFromPaidRenewal(ATTEMPT_ID, "sub_renewal", "in_first_paid");
        verifyNoInteractions(contracts, billing, invoices);
    }

    @Test
    void 紐付け済みの継続入金から予約を再照合しない() {
        String cycle = paidInvoice("subscription_cycle", METADATA);
        signed(cycle);
        var attempt = registeredAttempt();
        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");

        assertThat(dispatcher.handle(cycle, SIGNATURE)).isTrue();
        verifyNoInteractions(contracts, billing, invoices, schedules);
    }

    @Test
    void 先着判定のDBが一時的に読めない場合もStripeに再送を求める() {
        String payload = paidInvoice("subscription_create", METADATA);
        signed(payload);
        var failure = new QueryTimeoutException("DB");
        when(attempts.findById(ATTEMPT_ID)).thenThrow(failure);

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class)
                .hasCause(failure);
        verifyNoInteractions(contracts, billing);
    }

    @Test
    void 署名不正は試行や契約を読む前に拒否する() {
        String payload = paidInvoice("subscription_create", METADATA);
        when(stripe.constructBillingSubscriptionEvent(payload, SIGNATURE))
                .thenThrow(new IllegalArgumentException("signature"));

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(attempts, contracts, billing);
    }

    private BillingSubscriptionWebhookEventInfo signed(String payload) {
        var event = new BillingSubscriptionWebhookEventInfo(
                "evt_first_paid", "invoice.paid", false, null, null, "sub_renewal", null, null, null);
        when(stripe.constructBillingSubscriptionEvent(payload, SIGNATURE)).thenReturn(event);
        return event;
    }

    private BillingCheckoutAttemptEntity registeredAttempt() {
        var attempt = mock(BillingCheckoutAttemptEntity.class);
        when(attempts.findById(ATTEMPT_ID)).thenReturn(Optional.of(attempt));
        when(attempt.getContractId()).thenReturn(CONTRACT_ID);
        when(attempt.getStripeCustomerRef()).thenReturn("cus_billing");
        when(attempt.getStripeLivemode()).thenReturn(false);
        when(attempt.getStatus()).thenReturn(BillingCheckoutAttemptStatus.ACTIVE);
        when(attempt.getMonthlyAmount()).thenReturn(3300L);
        when(attempt.getNextStartAt()).thenReturn(Instant.ofEpochSecond(START));
        when(attempt.getStripePriceRef()).thenReturn("price_monthly");
        when(attempt.getStripeScheduleRef()).thenReturn("schedule");
        when(attempt.getStripePaymentMethodRef()).thenReturn("payment_method");
        when(attempt.getVerifiedCheckoutEventRef()).thenReturn("evt_initial");
        when(attempt.getQuoteSnapshot()).thenReturn("{\"monthly\":{\"taxName\":\"消費税\",\"taxRateBasisPoints\":1000}}");
        return attempt;
    }

    private static final long START = Instant.parse("2027-01-01T00:00:00+09:00").getEpochSecond();
    private static final long END = Instant.ofEpochSecond(START).atZone(ZoneId.of("Asia/Tokyo")).plusMonths(1).toEpochSecond();

    private InvoiceView invoice() {
        return invoiceWith(line(3300, 300, "price_monthly", START, END));
    }

    private InvoiceLineView line(long amount, long tax, String price, long start, long end) {
        return new InvoiceLineView("il_first", "月額", BigDecimal.ONE, amount, 0, tax,
                true, false, 1000, "消費税", price, start, end);
    }

    private InvoiceView invoiceWith(InvoiceLineView line) {
        return new InvoiceView("in_first_paid", "cus_billing", "sub_renewal", "paid", "subscription_create",
                "jpy", 3300, 0, 300, 3300, START, START, null, null, null, List.of(line), true);
    }

    private String paidInvoice(String reason, String metadata) {
        return """
                {
                    "id": "evt_first_paid",
                    "type": "invoice.paid",
                    "livemode": false,
                    "created": 1798761600,
                    "data": {"object": {
                        "id": "in_first_paid",
                        "object": "invoice",
                        "billing_reason": "%s",
                        "status": "paid", "currency": "jpy", "amount_paid": 3300, "total": 3300,
                        "subscription": "sub_renewal",
                        "customer": "cus_billing",
                        "subscription_details": {"metadata": {%s}}
                    }}
                }
                """.formatted(reason, metadata);
    }

    private String basilPaidInvoice() {
        return """
                {
                    "id": "evt_first_paid",
                    "type": "invoice.paid",
                    "api_version": "2025-07-30.basil",
                    "livemode": false,
                    "created": 1798761600,
                    "data": {"object": {
                        "id": "in_first_paid",
                        "object": "invoice",
                        "billing_reason": "subscription_create",
                        "status": "paid", "currency": "jpy", "amount_paid": 3300, "total": 3300,
                        "customer": "cus_billing",
                        "parent": {"type": "subscription_details", "subscription_details": {
                            "subscription": "sub_renewal", "metadata": {%s}
                        }}
                    }}
                }
                """.formatted(METADATA);
    }
}
