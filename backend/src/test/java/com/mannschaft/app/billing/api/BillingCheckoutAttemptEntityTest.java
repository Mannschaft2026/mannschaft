package com.mannschaft.app.billing.api;

import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingCheckoutAttemptEntityTest {
    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");

    @Test
    void 同じStripe証拠の再送は確定済みの試行を上書きしない() {
        var attempt = BillingCheckoutAttemptEntity.builder().status(BillingCheckoutAttemptStatus.RESERVED).build();
        attempt.attachSession("cs_checkout", NOW);
        attempt.recordInitial("evt_checkout", "pi_initial", "in_initial", "pm_card", false, NOW);
        attempt.markScheduleCreating(NOW);
        attempt.attachSchedule("sub_sched_renewal", NOW);
        attempt.markActive(NOW);
        attempt.attachSubscription("sub_renewal", NOW);

        attempt.recordInitial("evt_replay", "pi_initial", "in_initial", "pm_card", false, NOW.plusSeconds(3));
        attempt.attachSubscription("sub_renewal", NOW.plusSeconds(3));

        assertThat(attempt.getVerifiedCheckoutEventRef()).isEqualTo("evt_checkout");
        assertThat(attempt.getUpdatedAt()).isEqualTo(NOW);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.ACTIVE);
    }

    @Test
    void 入金証拠が未確定の試行へ継続契約を紐付けできない() {
        var attempt = BillingCheckoutAttemptEntity.builder().status(BillingCheckoutAttemptStatus.RESERVED).build();

        assertThatThrownBy(() -> attempt.attachSubscription("sub_renewal", NOW))
                .isInstanceOf(IllegalStateException.class);

        assertThat(attempt.getStripeSubscriptionRef()).isNull();
    }
}
