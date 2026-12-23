package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SetupIntent;
import com.stripe.model.checkout.Session;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingApprovedCheckoutWebhookDispatcherTest {
    @Test void 署名検証に失敗したイベントでは正本取得も状態更新もしない() {
        var provider = mock(StripePaymentProvider.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var schedules = mock(BillingCheckoutScheduleFlow.class);
        var mapper = new ObjectMapper();
        var dispatcher = new BillingApprovedCheckoutWebhookDispatcher(provider, gateway, tx, schedules, new StripeBillingPayloadParser(mapper), mapper);
        when(provider.constructEvent("payload", "bad-signature")).thenThrow(new IllegalArgumentException("invalid signature"));
        assertThatThrownBy(() -> dispatcher.handle("payload", "bad-signature")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(gateway, tx, schedules);
    }

    @Test void 署名済みイベントから正本を再取得し異なるPMやモードを拒否する() throws Exception {
        var provider = mock(StripePaymentProvider.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var schedules = mock(BillingCheckoutScheduleFlow.class);
        var mapper = new ObjectMapper();
        var dispatcher = new BillingApprovedCheckoutWebhookDispatcher(provider, gateway, tx, schedules, new StripeBillingPayloadParser(mapper), mapper);
        UUID attempt = UUID.randomUUID();
        String payload = "{\"id\":\"evt_fixed\",\"type\":\"checkout.session.completed\",\"livemode\":false,\"created\":1,\"data\":{\"object\":{\"object\":\"checkout.session\",\"id\":\"cs_fixed\",\"metadata\":{\"billingCheckoutAttemptId\":\""+attempt+"\"}}}}";
        when(provider.constructEvent(payload, "signature")).thenReturn(new StripePaymentProvider.WebhookEventInfo(
                "checkout.session.completed", "cs_fixed", null, null, null, null, null, null, null, null, null));
        var session = mock(Session.class); var intent = mock(PaymentIntent.class); var method = mock(PaymentMethod.class);
        when(gateway.retrieveCheckout("cs_fixed")).thenReturn(session);
        when(session.getId()).thenReturn("cs_fixed"); when(session.getMode()).thenReturn("payment");
        when(session.getLivemode()).thenReturn(false); when(session.getPaymentIntent()).thenReturn("pi_fixed");
        var metadata = Map.of("billingCheckoutAttemptId", attempt.toString());
        when(session.getMetadata()).thenReturn(metadata);
        when(gateway.retrievePaymentIntent("pi_fixed")).thenReturn(intent);
        when(intent.getId()).thenReturn("pi_fixed"); when(intent.getLivemode()).thenReturn(false);
        when(intent.getMetadata()).thenReturn(metadata); when(intent.getPaymentMethod()).thenReturn("pm_fixed");
        when(gateway.retrievePaymentMethod("pm_fixed")).thenReturn(method);
        when(method.getId()).thenReturn("pm_fixed"); when(method.getLivemode()).thenReturn(false);
        assertThat(dispatcher.handle(payload, "signature")).isTrue();
        var evidence = ArgumentCaptor.forClass(BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence.class);
        verify(tx).acceptVerifiedCheckout(eq(attempt), evidence.capture());
        verify(schedules).schedule(attempt);
        assertThat(evidence.getValue().eventId()).isEqualTo("evt_fixed");
        when(method.getId()).thenReturn("pm_other");
        assertThatThrownBy(() -> dispatcher.handle(payload, "signature")).isInstanceOf(StripeWebhookRetryableException.class);
        when(method.getId()).thenReturn("pm_fixed"); when(session.getLivemode()).thenReturn(true);
        assertThatThrownBy(() -> dispatcher.handle(payload, "signature")).isInstanceOf(StripeWebhookRetryableException.class);
        verify(tx, times(1)).acceptVerifiedCheckout(any(), any());
        when(session.getLivemode()).thenReturn(false); when(session.getMode()).thenReturn("setup");
        when(session.getPaymentIntent()).thenReturn(null); when(session.getSetupIntent()).thenReturn("seti_fixed");
        var setup = mock(SetupIntent.class);
        when(gateway.retrieveSetupIntent("seti_fixed")).thenReturn(setup);
        when(setup.getId()).thenReturn("seti_fixed"); when(setup.getLivemode()).thenReturn(false);
        when(setup.getMetadata()).thenReturn(metadata); when(setup.getPaymentMethod()).thenReturn("pm_fixed");
        assertThat(dispatcher.handle(payload, "signature")).isTrue();
        verify(tx, times(2)).acceptVerifiedCheckout(eq(attempt), any());
    }
}
