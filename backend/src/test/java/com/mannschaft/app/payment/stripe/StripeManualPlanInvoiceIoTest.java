package com.mannschaft.app.payment.stripe;

import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceItem;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.InvoiceLineItemCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceFinalizeInvoiceParams;
import com.stripe.param.InvoiceItemCreateParams;
import com.stripe.param.InvoicePayParams;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StripeManualPlanInvoiceIoTest {
    private final StripeManualPlanInvoiceIo io = new StripeManualPlanInvoiceIo();
    private final ApprovedPlanInvoiceVerifier.Line line = new ApprovedPlanInvoiceVerifier.Line(
            "plan difference", 1100, 1000, 100, "jpy",
            List.of(new ApprovedPlanInvoiceVerifier.Tax("txr_approved", 100)), List.of());
    private final ApprovedPlanInvoiceVerifier.Terms terms = new ApprovedPlanInvoiceVerifier.Terms(
            "operation", "contract", "cus_approved", "sub_current", "pm_approved",
            "jpy", 1100, 1000, 100, List.of(line));

    @Test
    void 指定カードの手動請求書を自動回収なしで作成し確定する() throws Exception {
        var draft = mock(Invoice.class);
        when(draft.getId()).thenReturn("in_diff");
        when(draft.getAutoAdvance()).thenReturn(false);
        when(draft.getCollectionMethod()).thenReturn("charge_automatically");
        when(draft.getStatus()).thenReturn("draft");
        when(draft.getCustomer()).thenReturn("cus_approved");
        var customer = new Customer();
        customer.setId("cus_approved");
        customer.setBalance(0L);
        var finalized = openInvoice("pm_approved", 1100L);
        try (var invoices = mockStatic(Invoice.class); var customers = mockStatic(Customer.class);
             var items = mockStatic(InvoiceItem.class)) {
            invoices.when(() -> Invoice.create(any(InvoiceCreateParams.class), any(RequestOptions.class))).thenReturn(draft);
            invoices.when(() -> Invoice.retrieve("in_diff")).thenReturn(draft);
            customers.when(() -> Customer.retrieve("cus_approved")).thenReturn(customer);
            when(draft.finalizeInvoice(any(InvoiceFinalizeInvoiceParams.class), any(RequestOptions.class)))
                    .thenReturn(finalized);

            assertThat(io.createDraft(terms, "invoice-create")).isEqualTo("in_diff");
            io.addLine("in_diff", terms, line, 0, "invoice-line");
            assertThat(ApprovedPlanInvoiceVerifier.matches(terms, io.finalizeInvoice("in_diff", "invoice-finalize")))
                    .isTrue();

            var create = ArgumentCaptor.forClass(InvoiceCreateParams.class);
            var createKey = ArgumentCaptor.forClass(RequestOptions.class);
            invoices.verify(() -> Invoice.create(create.capture(), createKey.capture()));
            assertThat(create.getValue().getDefaultPaymentMethod()).isEqualTo("pm_approved");
            assertThat(create.getValue().getAutoAdvance()).isFalse();
            assertThat(create.getValue().getSubscription()).isNull();
            assertThat(create.getValue().getMetadata()).isEqualTo(Map.of(
                    StripeManualPlanInvoiceIo.OPERATION, "operation", StripeManualPlanInvoiceIo.CONTRACT, "contract",
                    StripeManualPlanInvoiceIo.SUBSCRIPTION, "sub_current"));
            assertThat(createKey.getValue().getIdempotencyKey()).isEqualTo("invoice-create");

            var item = ArgumentCaptor.forClass(InvoiceItemCreateParams.class);
            var itemKey = ArgumentCaptor.forClass(RequestOptions.class);
            items.verify(() -> InvoiceItem.create(item.capture(), itemKey.capture()));
            assertThat(item.getValue().getTaxRates()).containsExactly("txr_approved");
            assertThat(item.getValue().getInvoice()).isEqualTo("in_diff");
            assertThat(itemKey.getValue().getIdempotencyKey()).isEqualTo("invoice-line");
            var finalize = ArgumentCaptor.forClass(InvoiceFinalizeInvoiceParams.class);
            var finalizeKey = ArgumentCaptor.forClass(RequestOptions.class);
            verify(draft).finalizeInvoice(finalize.capture(), finalizeKey.capture());
            assertThat(finalize.getValue().getAutoAdvance()).isFalse();
            assertThat(finalizeKey.getValue().getIdempotencyKey()).isEqualTo("invoice-finalize");
        }
    }

    @Test
    void 支払直前に全明細を再照合し指定カードを明示する() throws Exception {
        var invoice = openInvoice("pm_approved", 1100L);
        try (var invoices = mockStatic(Invoice.class)) {
            invoices.when(() -> Invoice.retrieve("in_diff")).thenReturn(invoice);
            io.pay("in_diff", "pi_approved", terms, "invoice-pay");
            var payment = ArgumentCaptor.forClass(InvoicePayParams.class);
            var key = ArgumentCaptor.forClass(RequestOptions.class);
            verify(invoice).pay(payment.capture(), key.capture());
            assertThat(payment.getValue().getPaymentMethod()).isEqualTo("pm_approved");
            assertThat(payment.getValue().getOffSession()).isFalse();
            assertThat(payment.getValue().getPaidOutOfBand()).isNull();
            assertThat(key.getValue().getIdempotencyKey()).isEqualTo("invoice-pay");
        }
    }

    @Test
    void カードまたは請求残額が異なる場合は支払を呼ばない() throws Exception {
        var wrongCard = openInvoice("pm_other", 1100L);
        var appliedCredit = openInvoice("pm_approved", 1099L);
        try (var invoices = mockStatic(Invoice.class)) {
            invoices.when(() -> Invoice.retrieve("in_diff")).thenReturn(wrongCard, appliedCredit);
            assertThatThrownBy(() -> io.pay("in_diff", "pi_approved", terms, "invoice-pay")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> io.pay("in_diff", "pi_approved", terms, "invoice-pay")).isInstanceOf(IllegalStateException.class);
            verify(wrongCard, never()).pay(any(InvoicePayParams.class), any(RequestOptions.class));
            verify(appliedCredit, never()).pay(any(InvoicePayParams.class), any(RequestOptions.class));
        }
    }

    private Invoice openInvoice(String paymentMethod, long amountDue) {
        var invoice = mock(Invoice.class);
        when(invoice.getId()).thenReturn("in_diff");
        when(invoice.getAutoAdvance()).thenReturn(false);
        when(invoice.getCollectionMethod()).thenReturn("charge_automatically");
        when(invoice.getStatus()).thenReturn("open");
        when(invoice.getAmountPaid()).thenReturn(0L);
        when(invoice.getAmountDue()).thenReturn(amountDue);
        when(invoice.getAmountRemaining()).thenReturn(amountDue);
        when(invoice.getTotal()).thenReturn(1100L);
        when(invoice.getTotalExcludingTax()).thenReturn(1000L);
        when(invoice.getStartingBalance()).thenReturn(0L);
        when(invoice.getBillingReason()).thenReturn("manual");
        when(invoice.getCustomer()).thenReturn("cus_approved");
        when(invoice.getCurrency()).thenReturn("jpy");
        when(invoice.getDefaultPaymentMethod()).thenReturn(paymentMethod);
        when(invoice.getPaymentIntent()).thenReturn("pi_approved");
        when(invoice.getMetadata()).thenReturn(Map.of(
                StripeManualPlanInvoiceIo.OPERATION, "operation", StripeManualPlanInvoiceIo.CONTRACT, "contract",
                StripeManualPlanInvoiceIo.SUBSCRIPTION, "sub_current"));
        var totalTax = new Invoice.TotalTaxAmount();
        totalTax.setAmount(100L);
        when(invoice.getTotalTaxAmounts()).thenReturn(List.of(totalTax));

        var invoiceLine = new InvoiceLineItem();
        invoiceLine.setDescription("plan difference");
        invoiceLine.setCurrency("jpy");
        invoiceLine.setAmount(1100L);
        invoiceLine.setAmountExcludingTax(1000L);
        invoiceLine.setMetadata(Map.of("billingApprovedLineIndex", "0"));
        var tax = new InvoiceLineItem.TaxAmount();
        tax.setTaxRate("txr_approved");
        tax.setAmount(100L);
        tax.setInclusive(true);
        invoiceLine.setTaxAmounts(List.of(tax));
        var lines = mock(InvoiceLineItemCollection.class);
        when(lines.autoPagingIterable()).thenReturn(List.of(invoiceLine));
        when(invoice.getLines()).thenReturn(lines);
        return invoice;
    }
}
