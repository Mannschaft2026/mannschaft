package com.mannschaft.app.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
    private final BillingInvoiceProjectionService service = new BillingInvoiceProjectionService(
            mock(StripeBillingPayloadParser.class), customers, contracts, mock(BillingPriceBandVersionRepository.class),
            invoices, lines, metadata, mock(StripeInvoiceRetriever.class));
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
