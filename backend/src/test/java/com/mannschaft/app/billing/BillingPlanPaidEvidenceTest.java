package com.mannschaft.app.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BillingPlanPaidEvidenceTest {
    private static final String PAYLOAD = """
            {"data":{"object":{"object":"invoice","id":"in_1","customer":"cus_1",
             "payment_intent":"pi_1","currency":"jpy","amount_paid":777,"status":"paid","billing_reason":"manual",
             "metadata":{"billingOperationId":"op_1","billingContractId":"contract_1","billingApprovedSubscriptionId":"sub_1"}}}}
            """;
    @Test void 署名済みカード支払のみ記録し同一証跡の再送は冪等() throws Exception {
        var stripe = mock(StripePaymentProvider.class);
        var store = mock(BillingPlanCompensationStore.class);
        var reader = mock(BillingPlanPaidEvidence.IntentReader.class);
        when(stripe.constructInvoiceEvent(PAYLOAD, "sig")).thenReturn(new StripePaymentProvider.InvoiceWebhookEventInfo(
                "evt_1", "invoice.paid", false, null, "in_1", "paid", "manual", 777L, "pi_1", null, null, null));
        when(reader.read("pi_1")).thenReturn(new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_1", "pm_1", "card", "succeeded", 777L, "jpy"));
        when(store.recordPaid("op_1", "evt_1", "contract_1", "cus_1", "sub_1", "in_1", "pi_1", "pm_1", 777L, "JPY"))
                .thenReturn(true, false);
        when(store.recordedPaidMatches("op_1", "evt_1", "contract_1", "cus_1", "sub_1", "in_1", "pi_1", "pm_1", 777L, "JPY")).thenReturn(true);
        var verifier = new BillingPlanPaidEvidence(stripe, reader, store, new ObjectMapper());
        assertThat(verifier.accept(PAYLOAD, "sig")).isEqualTo(BillingPlanPaidEvidence.Result.RECORDED);
        assertThat(verifier.accept(PAYLOAD, "sig")).isEqualTo(BillingPlanPaidEvidence.Result.REPLAY);
        when(reader.read("pi_1")).thenReturn(new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_1", "pm_1", "sepa_debit", "succeeded", 777L, "jpy"));
        assertThat(verifier.accept(PAYLOAD, "sig")).isEqualTo(BillingPlanPaidEvidence.Result.REJECTED);
        verify(store, times(2)).recordPaid(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyLong(), anyString());
    }
    @Test void 署名不正または取引の不整合は保存しない() throws Exception {
        var stripe = mock(StripePaymentProvider.class);
        var store = mock(BillingPlanCompensationStore.class);
        var reader = mock(BillingPlanPaidEvidence.IntentReader.class);
        var verifier = new BillingPlanPaidEvidence(stripe, reader, store, new ObjectMapper());
        when(stripe.constructInvoiceEvent(PAYLOAD, "bad")).thenThrow(new IllegalArgumentException("signature"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> verifier.accept(PAYLOAD, "bad"))
                .isInstanceOf(IllegalArgumentException.class);
        when(stripe.constructInvoiceEvent(PAYLOAD, "sig")).thenReturn(new StripePaymentProvider.InvoiceWebhookEventInfo(
                "evt_1", "invoice.paid", false, null, "in_1", "paid", "manual", 777L, "pi_1", null, null, null));
        var invalid = java.util.List.of(
            new BillingPlanPaidEvidence.Intent("pi_other", "in_1", "cus_1", "pm_1", "card", "succeeded", 777L, "jpy"),
            new BillingPlanPaidEvidence.Intent("pi_1", "in_other", "cus_1", "pm_1", "card", "succeeded", 777L, "jpy"),
            new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_other", "pm_1", "card", "succeeded", 777L, "jpy"),
            new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_1", "pm_1", "card", "processing", 777L, "jpy"),
            new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_1", "pm_1", "card", "succeeded", 778L, "jpy"),
            new BillingPlanPaidEvidence.Intent("pi_1", "in_1", "cus_1", "pm_1", "card", "succeeded", 777L, "usd"));
        for (var evidence : invalid) {
            when(reader.read("pi_1")).thenReturn(evidence);
            assertThat(verifier.accept(PAYLOAD, "sig")).isEqualTo(BillingPlanPaidEvidence.Result.REJECTED);
        }
        verifyNoInteractions(store);
    }
}
