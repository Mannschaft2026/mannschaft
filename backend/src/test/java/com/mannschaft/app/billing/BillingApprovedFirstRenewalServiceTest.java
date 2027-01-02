package com.mannschaft.app.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.api.BillingCheckoutRecoveryRenewal;
import com.mannschaft.app.billing.api.CampaignCheckoutService;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingSubscriptionWebhookEventInfo;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingApprovedFirstRenewalServiceTest {
    private static final long START = 1_798_729_200L;
    private static final long END = 1_801_407_600L;
    private static final String PAYLOAD = """
            {"id":"evt_renewal","type":"invoice.paid","livemode":false,"created":1798729210}
            """;
    private final UUID contractId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(START), ZoneId.of("Asia/Tokyo"));
    @Mock private StripePaymentProvider stripe;
    @Mock private WebhookIdempotencyService idempotency;
    @Mock private BillingContractService contracts;
    @Mock private BillingContractRepository contractRows;
    @Mock private BillingInvoiceProjectionService projection;
    @Mock private BillingPayerHandoverService handover;
    @Mock private BillingContractOperationRecoveryService recovery;
    @Mock private BillingPlanChangeConfirmationService planChanges;
    @Mock private InvoiceView invoice;
    @Mock private ApplicationEventPublisher events;
    @Mock private BillingCustomerJpaRepository billingCustomers;
    @Mock private BillingContractPriceReconcileRequestRecorder priceReconcileRequests;
    @Mock private BillingCheckoutRecoveryRenewal checkoutRecoveryRenewal;
    @Mock private CampaignCheckoutService campaignCheckout;
    @Mock private TransactionTemplate transactions;
    private StripeBillingPayloadParser parser;
    private BillingSubscriptionWebhookService service;

    @BeforeEach
    void setup() {
        parser = new StripeBillingPayloadParser(new ObjectMapper());
        service = serviceWithClock(clock);
    }

    private BillingSubscriptionWebhookService serviceWithClock(Clock serviceClock) {
        return new BillingSubscriptionWebhookService(stripe, idempotency, contracts, contractRows,
                projection, new BillingWebhookEventGate(idempotency, parser), parser, handover, recovery,
                planChanges, serviceClock, events, billingCustomers, priceReconcileRequests,
                checkoutRecoveryRenewal, campaignCheckout, transactions);
    }

    private BillingSubscriptionWebhookEventInfo event(String id) {
        return new BillingSubscriptionWebhookEventInfo(id, "invoice.paid", false,
                null, null, "sub_renewal", null, null, null);
    }

    @Test
    void 照合済みの通知は単一ゲートで正本請求と権利を一度だけ確定する() {
        when(invoice.id()).thenReturn("in_renewal");
        when(invoice.subscriptionRef()).thenReturn("sub_renewal");
        var owner = new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, 123L, null);
        when(projection.resolveBoundOwner(invoice)).thenReturn(Optional.of(owner));
        when(idempotency.tryBegin("evt_renewal", "invoice.paid", false, parser.sha256(PAYLOAD),
                "in_renewal", contractId, customerId)).thenReturn(true, false);

        assertThat(service.handleApprovedFirstRenewal(PAYLOAD, event("evt_renewal"), invoice,
                contractId, "sub_renewal", START, END)).isTrue();
        assertThat(service.handleApprovedFirstRenewal(PAYLOAD, event("evt_renewal"), invoice,
                contractId, "sub_renewal", START, END)).isTrue();

        verify(projection).projectApprovedFirstRenewal(invoice, owner, 1_798_729_210L);
        verify(contracts).completeApprovedFirstRenewal(eq(contractId), eq("sub_renewal"),
                eq(Instant.ofEpochSecond(START)),
                eq(Instant.ofEpochSecond(END)), any(BooleanSupplier.class));
        verify(idempotency).markProcessed("evt_renewal", WebhookProcessStatus.PROCESSED);
        verifyNoInteractions(stripe, contractRows, planChanges, handover, recovery);
    }

    @Test
    void UTCの時計を使う場合もStripeの開始終了時刻を変えず契約へ渡す() {
        Clock utcClock = Clock.fixed(Instant.ofEpochSecond(START), ZoneOffset.UTC);
        service = serviceWithClock(utcClock);
        when(invoice.id()).thenReturn("in_renewal");
        when(invoice.subscriptionRef()).thenReturn("sub_renewal");
        var owner = new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, 123L, null);
        when(projection.resolveBoundOwner(invoice)).thenReturn(Optional.of(owner));
        when(idempotency.tryBegin("evt_renewal", "invoice.paid", false, parser.sha256(PAYLOAD),
                "in_renewal", contractId, customerId)).thenReturn(true);

        assertThat(service.handleApprovedFirstRenewal(PAYLOAD, event("evt_renewal"), invoice,
                contractId, "sub_renewal", START, END)).isTrue();

        verify(contracts).completeApprovedFirstRenewal(eq(contractId), eq("sub_renewal"),
                eq(Instant.ofEpochSecond(START)), eq(Instant.ofEpochSecond(END)),
                any(BooleanSupplier.class));
    }

    @Test
    void 後続請求の候補だけで未払いと決めず所有者と環境が一致する確定記録を要求する() {
        when(invoice.id()).thenReturn("in_renewal");
        when(invoice.subscriptionRef()).thenReturn("sub_renewal");
        var owner = new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, 123L, null);
        when(projection.resolveBoundOwner(invoice)).thenReturn(Optional.of(owner));
        when(idempotency.tryBegin("evt_renewal", "invoice.paid", false, parser.sha256(PAYLOAD),
                "in_renewal", contractId, customerId)).thenReturn(true);
        var candidates = List.of("in_later_lifetime");
        when(projection.findLaterUnpaidRenewalRefs(owner, invoice, Instant.ofEpochSecond(END))).thenReturn(candidates);

        service.handleApprovedFirstRenewal(PAYLOAD, event("evt_renewal"), invoice, contractId, "sub_renewal", START, END);
        var evidence = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(contracts).completeApprovedFirstRenewal(eq(contractId), eq("sub_renewal"), any(), any(), evidence.capture());
        assertThat(evidence.getValue().getAsBoolean()).isFalse();

        when(idempotency.hasProcessedBillingPaymentFailure(false, contractId, customerId, candidates)).thenReturn(true);
        assertThat(evidence.getValue().getAsBoolean()).isTrue();
    }

    @Test
    void 署名済み封筒とイベントIDが異なる場合はDBやゲートへ渡さない() {
        when(invoice.subscriptionRef()).thenReturn("sub_renewal");
        assertThatThrownBy(() -> service.handleApprovedFirstRenewal(PAYLOAD, event("evt_other"), invoice,
                contractId, "sub_renewal", START, END)).isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(idempotency, contracts, projection, stripe);
    }

    @Test
    void 紐付け済みの請求先と契約が一致しない場合はゲートへ渡さない() {
        when(invoice.subscriptionRef()).thenReturn("sub_renewal");
        when(projection.resolveBoundOwner(invoice)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.handleApprovedFirstRenewal(PAYLOAD, event("evt_renewal"), invoice,
                contractId, "sub_renewal", START, END)).isInstanceOf(StripeWebhookRetryableException.class);
        verify(idempotency, never()).markProcessed("evt_renewal", WebhookProcessStatus.PROCESSED);
        verifyNoInteractions(contracts, stripe, planChanges);
    }
}
