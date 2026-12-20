package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingSubscriptionWebhookService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingSubscriptionWebhookEventInfo;
import java.util.Optional;
import java.util.UUID;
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
    private final BillingCheckoutFirstRenewalInvoiceDispatcher dispatcher =
            new BillingCheckoutFirstRenewalInvoiceDispatcher(stripe, attempts, contracts, billing, new ObjectMapper());

    @Test
    void 先着なら処理を確定せず紐付け後の同じイベントだけを既存処理へ渡す() {
        String payload = paidInvoice("subscription_create", METADATA);
        signed(payload);
        var attempt = registeredAttempt();

        assertThatThrownBy(() -> dispatcher.handle(payload, SIGNATURE))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(billing);

        when(attempt.getStripeSubscriptionRef()).thenReturn("sub_renewal");
        var contract = mock(BillingContractEntity.class);
        when(contracts.findByIdAndDeletedAtIsNull(CONTRACT_ID)).thenReturn(Optional.of(contract));
        when(contract.getPspSubscriptionRef()).thenReturn("sub_renewal");
        when(contract.getPspCustomerRef()).thenReturn("cus_billing");
        when(billing.handleSubscriptionEventIfBilling(payload, SIGNATURE)).thenReturn(true);

        assertThat(dispatcher.handle(payload, SIGNATURE)).isTrue();
        verify(billing).handleSubscriptionEventIfBilling(payload, SIGNATURE);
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
    void 旧契約の初回請求と新方式の通常更新は呼び出し元に委ねる() {
        String legacy = paidInvoice("subscription_create", "");
        String cycle = paidInvoice("subscription_cycle", METADATA);
        signed(legacy);
        signed(cycle);

        assertThat(dispatcher.handle(legacy, SIGNATURE)).isFalse();
        assertThat(dispatcher.handle(cycle, SIGNATURE)).isFalse();
        verifyNoInteractions(attempts, contracts, billing);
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

    private void signed(String payload) {
        when(stripe.constructBillingSubscriptionEvent(payload, SIGNATURE)).thenReturn(
                new BillingSubscriptionWebhookEventInfo(
                        "evt_first_paid", "invoice.paid", false, null, null, "sub_renewal", null, null, null));
    }

    private BillingCheckoutAttemptEntity registeredAttempt() {
        var attempt = mock(BillingCheckoutAttemptEntity.class);
        when(attempts.findById(ATTEMPT_ID)).thenReturn(Optional.of(attempt));
        when(attempt.getContractId()).thenReturn(CONTRACT_ID);
        when(attempt.getStripeCustomerRef()).thenReturn("cus_billing");
        when(attempt.getStripeLivemode()).thenReturn(false);
        return attempt;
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
                        "subscription": "sub_renewal",
                        "customer": "cus_billing",
                        "subscription_details": {"metadata": {%s}}
                    }}
                }
                """.formatted(reason, metadata);
    }
}
