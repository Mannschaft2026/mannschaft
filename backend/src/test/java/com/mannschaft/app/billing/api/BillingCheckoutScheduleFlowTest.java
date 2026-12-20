package com.mannschaft.app.billing.api;

import com.stripe.model.PaymentMethod;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.TaxRate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutScheduleFlowTest {
    @Test void 同じ試行のSchedule正本だけを保存し不一致なら保留する() throws Exception {
        var tx = mock(BillingCheckoutAttemptTransactionService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var flow = new BillingCheckoutScheduleFlow(tx, gateway);
        UUID attempt = UUID.randomUUID(), contract = UUID.randomUUID(), quote = UUID.randomUUID(), approval = UUID.randomUUID();
        var terms = new BillingApprovedCheckoutStripeGateway.Terms(attempt, contract, quote, approval, "TEAM", 42,
                "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000, 852, 3300, "JPY",
                Instant.parse("2027-01-31T15:00:00Z"), Instant.parse("2027-01-30T15:00:00Z"), "プラン", null, null);
        var d = new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_fixed", false, null);
        when(tx.beginSchedule(attempt)).thenReturn(d);
        var pm = mock(PaymentMethod.class); when(gateway.retrievePaymentMethod("pm_fixed")).thenReturn(pm);
        when(pm.getId()).thenReturn("pm_fixed"); when(pm.getCustomer()).thenReturn("cus_fixed"); when(pm.getLivemode()).thenReturn(false);
        var created = mock(SubscriptionSchedule.class); var actual = mock(SubscriptionSchedule.class);
        when(gateway.createSchedule(terms, "pm_fixed", false)).thenReturn(created); when(created.getId()).thenReturn("sched_fixed");
        when(gateway.retrieveSchedule("sched_fixed")).thenReturn(actual);
        when(actual.getId()).thenReturn("sched_fixed"); when(actual.getStatus()).thenReturn("not_started");
        when(actual.getCustomer()).thenReturn("cus_fixed"); when(actual.getLivemode()).thenReturn(false);
        when(actual.getMetadata()).thenReturn(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        var phase = mock(SubscriptionSchedule.Phase.class); var item = mock(SubscriptionSchedule.Phase.Item.class); var tax = mock(TaxRate.class);
        when(actual.getPhases()).thenReturn(List.of(phase)); when(phase.getStartDate()).thenReturn(terms.nextStart().getEpochSecond());
        when(phase.getDefaultPaymentMethod()).thenReturn("pm_fixed"); when(phase.getMetadata()).thenReturn(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        when(phase.getItems()).thenReturn(List.of(item)); when(item.getPrice()).thenReturn("price_fixed"); when(item.getQuantity()).thenReturn(1L);
        when(item.getTaxRates()).thenReturn(List.of(tax)); when(tax.getId()).thenReturn("txr_fixed");
        flow.schedule(attempt);
        var evidence = ArgumentCaptor.forClass(BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence.class);
        verify(tx).acceptVerifiedSchedule(eq(attempt), evidence.capture());
        assertThat(evidence.getValue().subscriptionId()).isNull();
        when(item.getPrice()).thenReturn("price_other");
        assertThatThrownBy(() -> flow.schedule(attempt)).isInstanceOf(RuntimeException.class);
        verify(tx, times(1)).acceptVerifiedSchedule(any(), any());
    }
    @Test void 確定済みの重複イベントは再起票しない() {
        var tx = mock(BillingCheckoutAttemptTransactionService.class); var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        UUID attempt = UUID.randomUUID();
        new BillingCheckoutScheduleFlow(tx, gateway).schedule(attempt);
        verifyNoInteractions(gateway);
    }
}
