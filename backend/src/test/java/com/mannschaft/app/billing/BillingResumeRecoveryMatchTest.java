package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class BillingResumeRecoveryMatchTest {
    @Test void 同一操作者と試行とStripe実物が全て一致した場合だけ回収する() {
        UUID operation = UUID.randomUUID();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "hash", operation, "sub_test", false, 123L)).isTrue();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 43L, "hash", operation, "sub_test", false, 123L)).isFalse();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "other", operation, "sub_test", false, 123L)).isFalse();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "hash", UUID.randomUUID(), "sub_test", false, 123L)).isFalse();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "hash", operation, "sub_other", false, 123L)).isFalse();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "hash", operation, "sub_test", true, 123L)).isFalse();
        assertThat(BillingResumeRecoveryMatch.matches(42L, "hash", operation, "sub_test", 42L, "hash", operation, "sub_test", false, null)).isFalse();
    }
}
