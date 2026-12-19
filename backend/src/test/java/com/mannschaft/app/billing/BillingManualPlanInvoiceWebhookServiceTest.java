package com.mannschaft.app.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.api.BillingManualPlanSettlementEntry;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanInvoiceWebhookServiceTest {
    private final UUID operation = UUID.randomUUID();
    private final String signedPayload = """
            {"data":{"object":{"object":"invoice","id":"in_test","customer":"cus_test","payment_intent":"pi_test",
              "currency":"jpy","amount_paid":1100,"status":"paid","billing_reason":"manual",
              "metadata":{"billingOperationId":"%s","billingContractId":"contract-test",
              "billingApprovedSubscriptionId":"sub_test"}}}}
            """.formatted(operation);
    private final StripePaymentProvider provider = mock(StripePaymentProvider.class);
    private final BillingContractOperationSagaService operations = mock(BillingContractOperationSagaService.class);
    private final BillingPlanCompensationStore store = mock(BillingPlanCompensationStore.class);
    private final BillingManualPlanInvoiceWebhookService service =
            new BillingManualPlanInvoiceWebhookService(provider, operations, store, new ObjectMapper());

    @Test
    void 独立請求の署名付き入金を予約と照合して保存する() {
        when(provider.constructInvoiceEvent(signedPayload, "signature")).thenReturn(event("manual", null));
        when(operations.isManualPlanInvoice(operation)).thenReturn(true);
        when(store.findOwnedInvoice("in_test", "cus_test", "pi_test"))
                .thenReturn(Optional.of(new BillingPlanCompensationStore.OwnedInvoice(operation, "WAITING_PAYMENT")));
        when(provider.retrieveCapturedCardPayment("pi_test")).thenReturn(Optional.of(
                new StripePaymentProvider.CapturedCardPayment("pi_test", "in_test", "cus_test", "pm_test", 1100, "jpy")));
        when(store.recordPaid(operation.toString(), "evt_paid", "contract-test", "cus_test", "sub_test",
                "in_test", "pi_test", "pm_test", 1100, "JPY")).thenReturn(true);

        assertThat(service.handlePaidIfOwned(signedPayload, "signature")).isTrue();
        verify(store).recordPaid(operation.toString(), "evt_paid", "contract-test", "cus_test", "sub_test",
                "in_test", "pi_test", "pm_test", 1100, "JPY");
    }

    @Test
    void 入金の再送で切替状態が未確定なら確定せず再送を要求する() {
        var settlement = mock(BillingManualPlanSettlementEntry.class);
        ReflectionTestUtils.setField(service, "settlement", settlement);
        when(provider.constructInvoiceEvent(signedPayload, "signature")).thenReturn(event("manual", null));
        when(operations.isManualPlanInvoice(operation)).thenReturn(true);
        when(store.findOwnedInvoice("in_test", "cus_test", "pi_test"))
                .thenReturn(Optional.of(new BillingPlanCompensationStore.OwnedInvoice(operation, "SWITCH_UNKNOWN")));
        when(provider.retrieveCapturedCardPayment("pi_test")).thenReturn(Optional.of(
                new StripePaymentProvider.CapturedCardPayment("pi_test", "in_test", "cus_test", "pm_test", 1100, "jpy")));
        when(store.recordedPaidMatches(operation.toString(), "evt_paid", "contract-test", "cus_test", "sub_test",
                "in_test", "pi_test", "pm_test", 1100, "JPY")).thenReturn(true);
        when(settlement.reconcile(operation, "in_test", "pi_test")).thenReturn(
                BillingManualPlanInvoiceSettlementService.Result.AWAITING_RESULT,
                BillingManualPlanInvoiceSettlementService.Result.APPLIED);

        assertThatThrownBy(() -> service.handlePaidIfOwned(signedPayload, "signature"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        assertThat(service.handlePaidIfOwned(signedPayload, "signature")).isTrue();
    }

    @Test
    void 確定参照が異なると再送を要求し決済情報には触れない() {
        when(provider.constructInvoiceEvent(signedPayload, "signature")).thenReturn(event("manual", null));
        when(operations.isManualPlanInvoice(operation)).thenReturn(true);
        when(store.findOwnedInvoice("in_test", "cus_test", "pi_test")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.handlePaidIfOwned(signedPayload, "signature"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verify(provider, never()).retrieveCapturedCardPayment("pi_test");
    }

    @Test
    void 通常の購読請求を既存ルートに任せる() {
        when(provider.constructInvoiceEvent(signedPayload, "signature")).thenReturn(event("subscription_cycle", "sub_test"));

        assertThat(service.handlePaidIfOwned(signedPayload, "signature")).isFalse();
        verifyNoInteractions(store, operations);
    }

    private StripePaymentProvider.InvoiceWebhookEventInfo event(String reason, String subscription) {
        return new StripePaymentProvider.InvoiceWebhookEventInfo("evt_paid", "invoice.paid", false, subscription,
                "in_test", "paid", reason, 1100L, "pi_test", null, null, null);
    }
}
