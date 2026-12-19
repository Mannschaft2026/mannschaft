package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;

class PaymentApprovalBindingTest {
    @Test void 金額のない操作とゼロ円の取引は別の型で表す() {
        var action = new PaymentApprovalStore.ActionBinding("1", "session", "PORTAL", "org", "customer", "details");
        var zero = new PaymentApprovalStore.ZeroAmountBinding("1", "session", "PORTAL", "org", "customer", "JPY", "details", "method");
        assertThat(action).isNotEqualTo(zero);
        assertThatThrownBy(() -> new PaymentApprovalStore.ZeroAmountBinding("1", "session", "CHANGE", "org", "key", "", "details", "method"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentApprovalStore.ActionBinding("1", "session", "PORTAL", "org", "", "details"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
