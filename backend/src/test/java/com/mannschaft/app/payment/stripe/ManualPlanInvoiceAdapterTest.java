package com.mannschaft.app.payment.stripe;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ManualPlanInvoiceAdapterTest {
    @Test void 確定後の全照合が一致する時だけ指定カードで支払う() {
        var io = mock(ManualPlanInvoiceAdapter.StripeIo.class);
        var line = new ApprovedPlanInvoiceVerifier.Line("fee", 1200L, 1100L, 100L, "jpy", List.of(new ApprovedPlanInvoiceVerifier.Tax("txr", 100L)), List.of());
        var terms = new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "sub", "pm", "jpy", 1200L, 1100L, 100L, List.of(line));
        when(io.createDraft(terms, "plan-invoice:op:create")).thenReturn("in_test");
        when(io.finalizeInvoice("in_test", "plan-invoice:op:finalize"))
                .thenReturn(new ApprovedPlanInvoiceVerifier.Finalized("open", true, terms));
        var adapter = new ManualPlanInvoiceAdapter(io);
        adapter.execute(terms);
        verify(io).addLine("in_test", terms, line, 0, "plan-invoice:op:line:0");
        verify(io).pay("in_test", terms, "plan-invoice:op:pay");
    }

    @Test void 確定後の一部明細欠落は支払いを発生させない() {
        var io = mock(ManualPlanInvoiceAdapter.StripeIo.class);
        var line = new ApprovedPlanInvoiceVerifier.Line("fee", 1200L, 1100L, 100L, "jpy", List.of(new ApprovedPlanInvoiceVerifier.Tax("txr", 100L)), List.of());
        var terms = new ApprovedPlanInvoiceVerifier.Terms("op", "contract", "cus", "sub", "pm", "jpy", 1200L, 1100L, 100L, List.of(line));
        when(io.createDraft(terms, "plan-invoice:op:create")).thenReturn("in_test");
        when(io.finalizeInvoice("in_test", "plan-invoice:op:finalize"))
                .thenReturn(new ApprovedPlanInvoiceVerifier.Finalized("open", false, terms));
        assertThatThrownBy(() -> new ManualPlanInvoiceAdapter(io).execute(terms)).isInstanceOf(IllegalStateException.class);
        verify(io, never()).pay(anyString(), any(ApprovedPlanInvoiceVerifier.Terms.class), anyString());
    }
}
