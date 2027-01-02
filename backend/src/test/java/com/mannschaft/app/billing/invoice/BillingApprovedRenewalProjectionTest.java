package com.mannschaft.app.billing.invoice;

import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceEntity;
import com.mannschaft.app.billing.api.BillingInvoiceJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceLineEntity;
import com.mannschaft.app.billing.api.BillingInvoiceLineJpaRepository;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingApprovedRenewalProjectionTest {
    private static final long START = 1_798_729_200L;
    private static final long END = 1_801_407_600L;
    private final UUID customerId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID invoiceId = UUID.randomUUID();
    private final BillingInvoiceOwner owner = new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, 123L, null);
    @Mock private StripeBillingPayloadParser parser;
    @Mock private BillingCustomerJpaRepository customers;
    @Mock private BillingContractRepository contracts;
    @Mock private BillingInvoiceJpaRepository invoices;
    @Mock private BillingInvoiceLineJpaRepository lines;
    @Mock private StripeSubscriptionMetadataVerifier metadata;
    @Mock private StripeInvoiceRetriever retriever;
    @InjectMocks private BillingInvoiceProjectionService service;

    @Test
    void より新しい未払投影が先にあってもStripe正本の支払済みへ収束する() {
        Instant paidEvent = Instant.ofEpochSecond(START + 10);
        Instant laterFinalized = paidEvent.plusSeconds(5);
        var existing = BillingInvoiceEntity.builder().billingCustomerId(customerId).contractId(contractId)
                .scopeKind(EntitlementScopeKind.USER).scopeId(123L).pspInvoiceRef("in_first")
                .pspSubscriptionRef("sub_first").status("OPEN").updatedAt(laterFinalized).build();
        existing.setId(invoiceId);
        var row = BillingInvoiceLineEntity.builder().invoiceId(invoiceId).pspLineRef("il_first").build();
        when(invoices.findByPspInvoiceRef("in_first")).thenReturn(Optional.of(existing));
        when(invoices.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(lines.findByInvoiceId(invoiceId)).thenReturn(List.of(row));

        service.projectApprovedFirstRenewal(invoice(), owner, paidEvent.getEpochSecond());

        assertThat(existing.getStatus()).isEqualTo("PAID");
        assertThat(existing.getUpdatedAt()).isEqualTo(laterFinalized);
        assertThat(existing.getPaidAt()).isEqualTo(paidEvent);
        assertThat(row.getPeriodEnd()).isEqualTo(Instant.ofEpochSecond(END));
        verifyNoInteractions(retriever);
    }

    @Test
    void 既存の請求先が異なる場合は投影を上書きしない() {
        var existing = BillingInvoiceEntity.builder().billingCustomerId(UUID.randomUUID()).contractId(contractId)
                .scopeKind(EntitlementScopeKind.USER).scopeId(123L).pspInvoiceRef("in_first")
                .pspSubscriptionRef("sub_first").status("OPEN").updatedAt(Instant.ofEpochSecond(START)).build();
        when(invoices.findByPspInvoiceRef("in_first")).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.projectApprovedFirstRenewal(invoice(), owner, START + 10))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verify(invoices, never()).saveAndFlush(any());
        verifyNoInteractions(lines, retriever);
    }

    @Test
    void 承認済み経路以外は内税を含んだ小計の例外を適用しない() {
        assertThatThrownBy(() -> service.project(invoice(), owner, "invoice.paid", START + 10))
                .isInstanceOf(BillingInvoiceProjectionRejectedException.class);

        verifyNoInteractions(invoices, lines, retriever);
    }

    private InvoiceView invoice() {
        var line = new InvoiceLineView("il_first", "月額", BigDecimal.ONE, 3300, 0, 300,
                true, false, 1000, "消費税", "price_first", START, END);
        return new InvoiceView("in_first", "cus_first", "sub_first", "paid", "subscription_create", "jpy",
                3300, 0, 300, 3300, START, START, null, null, null, List.of(line), true);
    }
}
