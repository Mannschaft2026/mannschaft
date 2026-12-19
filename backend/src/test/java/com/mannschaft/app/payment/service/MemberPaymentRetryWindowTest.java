package com.mannschaft.app.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class MemberPaymentRetryWindowTest {
    @Test
    void 不明な試行は送信開始から二十三時間未満だけ同じキーで再送する() {
        var now = LocalDateTime.of(2026, 12, 19, 12, 0);
        assertThat(MemberPaymentRetryWindow.permits(false, now.minusHours(23).plusNanos(1000), now)).isTrue();
        assertThat(MemberPaymentRetryWindow.permits(false, now.minusHours(23), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, now.minusHours(24), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, null, now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(false, now.plusSeconds(1), now)).isFalse();
        assertThat(MemberPaymentRetryWindow.permits(true, now.minusDays(5), now)).isTrue();
    }
}
