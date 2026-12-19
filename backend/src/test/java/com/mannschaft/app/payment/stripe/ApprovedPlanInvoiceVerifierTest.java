package com.mannschaft.app.payment.stripe;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ApprovedPlanInvoiceVerifierTest {
    @Test void 確定請求は契約と操作とカードと全明細が一致した場合だけ支払える() {
        var line = new ApprovedPlanInvoiceVerifier.Line("基本", 1200L, 1100L, 100L, "jpy", List.of(new ApprovedPlanInvoiceVerifier.Tax("txr", 100L)), List.of());
        var expected = new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "sub", "pm", "jpy", 1200L, 1100L, 100L, List.of(line));
        var good = new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "open", true, expected);
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, good)).isTrue();
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "draft", true, expected))).isFalse();
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "open", false, expected))).isFalse();
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "open", true,
                new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "sub", "other", "jpy", 1200L, 1100L, 100L, List.of(line))))).isFalse();
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "open", true,
                new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "other", "pm", "jpy", 1200L, 1100L, 100L, List.of(line))))).isFalse();
        assertThat(ApprovedPlanInvoiceVerifier.matches(expected, new ApprovedPlanInvoiceVerifier.Finalized("in", "pi", "open", true,
                new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "sub", "pm", "jpy", 1200L, 1100L, 100L, List.of())))).isFalse();
    }
}
