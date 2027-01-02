package com.mannschaft.app.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

class MemberPaymentRetryWindowTest {
    @Test
    void 不明な試行は送信開始から二十三時間未満だけ同じキーで再送する() {
        var now = Instant.parse("2026-12-19T12:00:00Z");
        assertThat(MemberPaymentRetryWindow.permits(false, now.minus(23, ChronoUnit.HOURS).plusNanos(1000), now)).isTrue();
        assertThat(MemberPaymentRetryWindow.permits(false, now.minus(23, ChronoUnit.HOURS), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, now.minus(24, ChronoUnit.HOURS), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, null, now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, now.plusSeconds(1), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(true, now.minus(5, ChronoUnit.DAYS), now)).isTrue();
    }
}
