package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.payment.stripe.StripeHandoverCancellation.State;
import com.stripe.model.Subscription;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionUpdateParams;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StripeHandoverCancellationTest {
    private static final String OLD = "sub_old_agreement";
    private static final Instant END = Instant.parse("2027-02-28T00:00:00Z");

    @Test
    void requestUsesTheApprovedAbsoluteEndAndRecoversAnExistingSchedule() throws Exception {
        var old = mock(Subscription.class);
        when(old.getId()).thenReturn(OLD);
        when(old.getStatus()).thenReturn("active");
        when(old.getCurrentPeriodEnd()).thenReturn(END.getEpochSecond());
        when(old.getCancelAt()).thenReturn(null);

        var scheduled = subscription(END, "active");
        scheduled.setCancelAt(END.getEpochSecond());
        when(old.update(any(SubscriptionUpdateParams.class), any(RequestOptions.class))).thenReturn(scheduled);

        try (var stripe = mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve(OLD)).thenReturn(old, scheduled);
            var gateway = new StripeHandoverCancellation();
            var handover = UUID.randomUUID();
            assertThat(gateway.schedule(OLD, END, handover)).isEqualTo(State.SCHEDULED);
            assertThat(gateway.schedule(OLD, END, handover)).isEqualTo(State.SCHEDULED);

            var params = ArgumentCaptor.forClass(SubscriptionUpdateParams.class);
            var options = ArgumentCaptor.forClass(RequestOptions.class);
            verify(old).update(params.capture(), options.capture());
            assertThat(params.getValue().getCancelAt()).isEqualTo(END.getEpochSecond());
            assertThat(params.getValue().getCancelAtPeriodEnd()).isNull();
            assertThat(options.getValue().getIdempotencyKey()).isEqualTo("billing-handover-old-end-" + handover);
        }
    }

    @Test
    void anAlreadyRenewedSubscriptionCannotBeScheduledForItsNewPeriod() throws Exception {
        var old = mock(Subscription.class);
        when(old.getId()).thenReturn(OLD);
        when(old.getStatus()).thenReturn("active");
        when(old.getCurrentPeriodEnd()).thenReturn(END.plusSeconds(31 * 86400L).getEpochSecond());

        try (var stripe = mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve(OLD)).thenReturn(old);
            assertThat(new StripeHandoverCancellation().schedule(OLD, END, UUID.randomUUID()))
                    .isEqualTo(State.DIFFERENT_PERIOD);
        }
        verify(old, never()).update(any(SubscriptionUpdateParams.class), any(RequestOptions.class));
    }

    @Test
    void onlyTheApprovedEndCountsAsACanceledContract() {
        var canceled = subscription(END, "canceled");
        canceled.setEndedAt(END.minusSeconds(1).getEpochSecond());
        assertThat(StripeHandoverCancellation.observe(canceled, OLD, END)).isEqualTo(State.DIFFERENT_PERIOD);
        canceled.setEndedAt(END.getEpochSecond());
        assertThat(StripeHandoverCancellation.observe(canceled, OLD, END)).isEqualTo(State.ENDED);
    }

    private Subscription subscription(Instant end, String status) {
        var subscription = new Subscription();
        subscription.setId(OLD);
        subscription.setStatus(status);
        subscription.setCurrentPeriodEnd(end.getEpochSecond());
        return subscription;
    }
}
