package com.mannschaft.app.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceEntity;
import com.mannschaft.app.billing.api.BillingInvoiceJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceLineJpaRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner.ContractSource;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DedicatedBillingInvoiceProjectionTest {
    private static final long OWNER_SCOPE = 10L;
    private static final String DEDICATED = "cus_contract";
    private static final String SHARED = "cus_scope";
    private static final String SUBSCRIPTION = "sub_contract";
    private static final String INVOICE = "in_contract";
    private final UUID contractId = UUID.randomUUID();
    private final UUID logicalCustomerId = UUID.randomUUID();
    private final UUID handoverId = UUID.randomUUID();

    private final BillingCustomerJpaRepository customers = mock(BillingCustomerJpaRepository.class);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final BillingInvoiceJpaRepository invoices = mock(BillingInvoiceJpaRepository.class);
    private final BillingInvoiceLineJpaRepository lines = mock(BillingInvoiceLineJpaRepository.class);
    private final StripeSubscriptionMetadataVerifier metadata = mock(StripeSubscriptionMetadataVerifier.class);
    private final StripeInvoiceRetriever retriever = mock(StripeInvoiceRetriever.class);
    private final StripeBillingPayloadParser parser = new StripeBillingPayloadParser(new ObjectMapper());
    private final BillingInvoiceProjectionService service = new BillingInvoiceProjectionService(
            parser, customers, contracts, mock(BillingPriceBandVersionRepository.class), invoices, lines, metadata, retriever,
            mock(CampaignPurchaseRepository.class), new ObjectMapper());
    private final BillingContractEntity contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.ORG)
            .scopeId(OWNER_SCOPE).organizationId(OWNER_SCOPE).billingCustomerId(logicalCustomerId)
            .pspCustomerRef(DEDICATED).handoverRequestId(handoverId).initialCardRegistrationId(UUID.randomUUID())
            .pspSubscriptionRef(SUBSCRIPTION).status(ContractStatus.ACTIVE).build();

    @BeforeEach
    void setUp() {
        contract.setId(contractId);
    }

    @Test
    void renewalUsesLogicalScopeOwnerAndDoesNotLetOlderFailureUndoPaidInvoice() {
        allowOwnerLock();
        when(contracts.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION)).thenReturn(Optional.of(contract));
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract));
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                logicalCustomerId, EntitlementScopeKind.ORG, OWNER_SCOPE, "ACTIVE")).thenReturn(Optional.of(owner(OWNER_SCOPE)));
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        var projectionOwner = service.resolveOwner(invoice(DEDICATED, "paid")).orElseThrow();
        assertThat(projectionOwner).isEqualTo(new BillingInvoiceOwner(logicalCustomerId, contractId,
                EntitlementScopeKind.ORG, OWNER_SCOPE, OWNER_SCOPE, ContractSource.DEDICATED_LINKED));

        var stored = new java.util.concurrent.atomic.AtomicReference<BillingInvoiceEntity>();
        when(invoices.findByPspInvoiceRef(INVOICE)).thenAnswer(call -> Optional.ofNullable(stored.get()));
        when(invoices.saveAndFlush(any())).thenAnswer(call -> {
            BillingInvoiceEntity row = call.getArgument(0);
            row.setId(UUID.randomUUID());
            stored.set(row);
            return row;
        });

        var projected = service.project(invoice(DEDICATED, "paid"), projectionOwner, "invoice.paid", 200L);
        assertThat(projected.eventStateApplied()).isTrue();
        assertThat(projected.servicePeriodEnd()).isEqualTo(400L);
        assertThat(service.project(invoice(DEDICATED, "open"), projectionOwner, "invoice.payment_failed", 100L).eventStateApplied()).isFalse();
        assertThat(stored.get().getStatus()).isEqualTo("PAID");
        assertThat(stored.get().getBillingCustomerId()).isEqualTo(logicalCustomerId);
        assertThat(stored.get().getContractId()).isEqualTo(contractId);
        assertThat(stored.get().getPaidAt()).isEqualTo(Instant.ofEpochSecond(200));
        var order = inOrder(contracts, invoices);
        order.verify(contracts).lockDedicatedInvoiceProjection(contractId, logicalCustomerId, DEDICATED, SUBSCRIPTION);
        order.verify(invoices).findByPspInvoiceRef(INVOICE);
        order.verify(invoices).saveAndFlush(any());
        verifyNoInteractions(metadata);
    }

    @Test
    void matchingMetadataBeforeSubscriptionBindingFindsOwnerWithoutAdvancingHandover() {
        contract.setPspSubscriptionRef(null);
        contract.setStatus(ContractStatus.PENDING_HANDOVER);
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract));
        when(metadata.matchesDedicatedSubscription(SUBSCRIPTION, DEDICATED, contractId, handoverId)).thenReturn(true);
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                logicalCustomerId, EntitlementScopeKind.ORG, OWNER_SCOPE, "ACTIVE")).thenReturn(Optional.of(owner(OWNER_SCOPE)));

        assertThat(service.resolveOwner(invoice(DEDICATED, "paid")).orElseThrow().source())
                .isEqualTo(ContractSource.DEDICATED_PROJECTION_ONLY);
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.PENDING_HANDOVER);
        assertThat(contract.getPspSubscriptionRef()).isNull();
    }

    @Test
    void paidEventSupersedesOpenSnapshotRetrievedInSameStripeSecond() {
        allowOwnerLock();
        var prior = BillingInvoiceEntity.builder().pspInvoiceRef(INVOICE).pspSubscriptionRef(SUBSCRIPTION)
                .billingCustomerId(logicalCustomerId).contractId(contractId).scopeKind(EntitlementScopeKind.ORG)
                .scopeId(OWNER_SCOPE).organizationId(OWNER_SCOPE).status("OPEN")
                .updatedAt(Instant.ofEpochSecond(200L, 200_000_000L)).build();
        prior.setId(UUID.randomUUID());
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        when(invoices.findByPspInvoiceRef(INVOICE)).thenReturn(Optional.of(prior));
        when(invoices.saveAndFlush(prior)).thenReturn(prior);
        var owner = new BillingInvoiceOwner(logicalCustomerId, contractId, EntitlementScopeKind.ORG,
                OWNER_SCOPE, OWNER_SCOPE, ContractSource.DEDICATED_LINKED);

        assertThat(service.project(invoice(DEDICATED, "paid"), owner, "invoice.paid", 200L).eventStateApplied()).isTrue();
        assertThat(prior.getStatus()).isEqualTo("PAID");
    }

    @Test
    void basilPaidInvoiceProjectsExactTaxBeforeDedicatedSubscriptionBinding() {
        allowOwnerLock();
        contract.setPspSubscriptionRef(null);
        contract.setStatus(ContractStatus.PENDING_HANDOVER);
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract));
        when(metadata.matchesDedicatedSubscription(SUBSCRIPTION, DEDICATED, contractId, handoverId)).thenReturn(true);
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                logicalCustomerId, EntitlementScopeKind.ORG, OWNER_SCOPE, "ACTIVE")).thenReturn(Optional.of(owner(OWNER_SCOPE)));
        when(invoices.saveAndFlush(any())).thenAnswer(call -> {
            BillingInvoiceEntity row = call.getArgument(0);
            row.setId(UUID.randomUUID());
            return row;
        });
        String invoice = """
                {"id":"in_contract","object":"invoice","customer":"cus_contract","status":"paid",
                 "billing_reason":"subscription_create","currency":"jpy","subtotal":3000,"subtotal_excluding_tax":2727,
                 "total":3000,"total_taxes":[{"amount":273,"tax_behavior":"inclusive","taxable_amount":2727}],
                 "parent":{"type":"subscription_details","subscription_details":{"subscription":"sub_contract"}},
                 "lines":{"has_more":false,"data":[{"id":"il_contract","description":"チーム契約","quantity":1,"amount":3000,
                    "taxes":[{"amount":273,"tax_behavior":"inclusive","taxable_amount":2727}],
                    "pricing":{"price_details":{"price":"price_contract"}},
                    "parent":{"type":"subscription_item_details","subscription_item_details":{"proration":false}}}]}}
                """;
        var incoming = parser.parseInvoice("""
                {"api_version":"2025-07-30.basil","data":{"object":%s}}
                """.formatted(invoice)).orElseThrow();
        assertThat(incoming.subscriptionRef()).isEqualTo(SUBSCRIPTION);
        assertThat(incoming.linesComplete()).isFalse();
        assertThat(parser.parseInvoiceObject(invoice.replace("\"parent\":{\"type\":\"subscription_details\"",
                "\"subscription\":\"sub_other\",\"parent\":{\"type\":\"subscription_details\""))
                .orElseThrow().subscriptionRef()).isNull();
        String completed = invoice
                .replace("\"taxes\":[{\"amount\":273,\"tax_behavior\":\"inclusive\",\"taxable_amount\":2727}]",
                        "\"tax_amounts\":[{\"amount\":273,\"inclusive\":true}],"
                                + "\"tax_rates\":[{\"percentage\":10.0,\"display_name\":\"消費税\"}]");
        when(retriever.retrieve(INVOICE)).thenReturn(parser.parseInvoiceObject(completed));
        var resolved = service.resolveOwner(incoming).orElseThrow();
        assertThat(resolved.source()).isEqualTo(ContractSource.DEDICATED_PROJECTION_ONLY);
        service.project(incoming, resolved, "invoice.paid", 200L);

        var captured = org.mockito.ArgumentCaptor.forClass(BillingInvoiceEntity.class);
        verify(invoices).saveAndFlush(captured.capture());
        assertThat(captured.getValue().getBillingCustomerId()).isEqualTo(logicalCustomerId);
        assertThat(captured.getValue().getStatus()).isEqualTo("PAID");
        assertThat(captured.getValue().getSubtotalAmount()).isEqualTo(2727L);
        assertThat(captured.getValue().getTaxAmount()).isEqualTo(273L);
        assertThat(captured.getValue().getTotalAmount()).isEqualTo(3000L);
    }

    @Test
    void ownerChangeBeforeLockPreventsInvoiceLookupAndWrites() {
        var owner = new BillingInvoiceOwner(logicalCustomerId, contractId, EntitlementScopeKind.ORG,
                OWNER_SCOPE, OWNER_SCOPE, ContractSource.DEDICATED_LINKED);

        assertThatThrownBy(() -> service.project(invoice(DEDICATED, "paid"), owner, "invoice.paid", 200L))
                .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
        verify(contracts).lockDedicatedInvoiceProjection(contractId, logicalCustomerId, DEDICATED, SUBSCRIPTION);
        verifyNoInteractions(invoices, lines, retriever);
    }

    private void allowOwnerLock() {
        when(contracts.lockDedicatedInvoiceProjection(contractId, logicalCustomerId, DEDICATED, SUBSCRIPTION))
                .thenReturn(Optional.of(0L));
    }

    @Test
    void knownDedicatedSubscriptionCannotBeClaimedByScopeCustomerOtherThanItsOwn() {
        when(contracts.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION)).thenReturn(Optional.of(contract));

        assertThat(service.resolveOwner(invoice(SHARED, "paid"))).isEmpty();
        verifyNoInteractions(customers, metadata);
    }

    @Test
    void signedSubscriptionReferencesResolveOnlyTheirBoundDedicatedOwner() {
        when(contracts.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION)).thenReturn(Optional.of(contract));
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract));
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                logicalCustomerId, EntitlementScopeKind.ORG, OWNER_SCOPE, "ACTIVE")).thenReturn(Optional.of(owner(OWNER_SCOPE)));

        assertThat(service.resolveKnownDedicatedOwner(SUBSCRIPTION, DEDICATED)).contains(
                new BillingInvoiceOwner(logicalCustomerId, contractId, EntitlementScopeKind.ORG,
                        OWNER_SCOPE, OWNER_SCOPE, ContractSource.DEDICATED_LINKED));
        assertThat(service.resolveKnownDedicatedOwner(SUBSCRIPTION, SHARED)).isEmpty();
        assertThat(service.resolveKnownDedicatedOwner("sub_other", DEDICATED)).isEmpty();
        verifyNoInteractions(metadata);
    }

    @Test
    void dedicatedInvoiceCannotUseALogicalCustomerForAnotherScope() {
        when(contracts.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION)).thenReturn(Optional.of(contract));
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract));
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                logicalCustomerId, EntitlementScopeKind.ORG, OWNER_SCOPE, "ACTIVE")).thenReturn(Optional.of(owner(99L)));

        assertThat(service.resolveOwner(invoice(DEDICATED, "paid"))).isEmpty();
        verifyNoInteractions(metadata);
    }

    @Test
    void duplicateDedicatedCustomerIsRejectedEvenWhenSubscriptionIsKnown() {
        when(contracts.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION)).thenReturn(Optional.of(contract));
        when(contracts.findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(DEDICATED))
                .thenReturn(List.of(contract, BillingContractEntity.builder().build()));

        assertThat(service.resolveOwner(invoice(DEDICATED, "paid"))).isEmpty();
        verifyNoInteractions(customers, metadata);
    }

    private BillingCustomerEntity owner(long scope) {
        var c = BillingCustomerEntity.builder().scopeKind(EntitlementScopeKind.ORG).scopeId(scope).organizationId(scope)
                .pspCustomerRef(SHARED).status("ACTIVE").build();
        c.setId(logicalCustomerId);
        return c;
    }

    private InvoiceView invoice(String customer, String status) {
        var line = new InvoiceLineView("il_dedicated", "チーム契約", BigDecimal.ONE, 1000L, 0L, 0L,
                false, false, null, null, null, 100L, 400L, true, true);
        return new InvoiceView(INVOICE, customer, SUBSCRIPTION, status, "subscription_cycle", "jpy",
                1000L, 0L, 0L, 1000L, 100L, 400L, null, null, null, List.of(line), true);
    }
}
