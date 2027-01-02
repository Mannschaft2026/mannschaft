package com.mannschaft.app.billing;

import com.mannschaft.app.billing.BillingHandoverFirstPaymentAttempt.Outcome;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class BillingHandoverFirstPaymentAttemptTest {
    private static final Instant PERIOD_END = Instant.parse("2026-12-29T03:00:00Z");

    @Test
    void reservesOnlyAtOrAfterTheOldPeriodEndAndKeepsTheFirstTimestamp() {
        var attempt = attempt();
        assertThat(attempt.reserveSubmission(PERIOD_END.minusSeconds(1))).isFalse();
        assertThat(attempt.getFirstSubmittedAt()).isNull();

        assertThat(attempt.reserveSubmission(PERIOD_END)).isTrue();
        assertThat(attempt.reserveSubmission(PERIOD_END.plus(22, ChronoUnit.HOURS))).isTrue();
        assertThat(attempt.reserveSubmission(PERIOD_END.plus(23, ChronoUnit.HOURS))).isFalse();
        assertThat(attempt.getFirstSubmittedAt()).isEqualTo(PERIOD_END);
    }

    @Test
    void neverSubmitsAtTheEndOfGraceEvenWhenNoCallWasPreviouslyMade() {
        var attempt = attempt();
        var deadline = PERIOD_END.plus(7, ChronoUnit.DAYS);
        assertThat(attempt.deadline()).isEqualTo(deadline);
        assertThat(attempt.reserveSubmission(deadline)).isFalse();
        attempt.applyDefiniteOutcome(Outcome.EXPIRED, deadline);
        assertThat(attempt.getOutcome()).isEqualTo(Outcome.EXPIRED);
    }

    @Test
    void aDefinitiveDeclineCannotBeRetriedOrOverwrittenByTheSameApproval() {
        var attempt = attempt();
        attempt.reserveSubmission(PERIOD_END);
        attempt.applyDefiniteOutcome(Outcome.DECLINED, PERIOD_END);

        assertThat(attempt.reserveSubmission(PERIOD_END.plusSeconds(1))).isFalse();
        assertThatIllegalStateException()
                .isThrownBy(() -> attempt.recordPaid("in_dedicated_paid"));
    }

    @Test
    void aPreviouslySubmittedPaymentCanBeRecordedAfterTheWriteWindowCloses() {
        var attempt = attempt();
        assertThatIllegalStateException()
                .isThrownBy(() -> attempt.recordPaid("in_dedicated_paid"));
        assertThat(attempt.reserveSubmission(PERIOD_END)).isTrue();

        attempt.recordPaid("in_dedicated_paid");
        assertThat(attempt.getPaidStripeInvoiceRef()).isEqualTo("in_dedicated_paid");
        assertThat(attempt.getOutcome()).isEqualTo(Outcome.PAID);
    }

    private BillingHandoverFirstPaymentAttempt attempt() {
        return new BillingHandoverFirstPaymentAttempt(UUID.randomUUID(), UUID.randomUUID(), "{}",
                PERIOD_END.minus(1, ChronoUnit.DAYS), PERIOD_END, PERIOD_END.plus(31, ChronoUnit.DAYS));
    }
}
