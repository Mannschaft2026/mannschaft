package com.mannschaft.app.billing;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 通常の subscription.updated の所有・重複・既存回収との接続を固定する。 */
@ExtendWith(MockitoExtension.class)
class BillingSubscriptionPriceReconcileEntryTest {
    @Mock StripePaymentProvider provider;
    @Mock WebhookIdempotencyService idempotency;
    @Mock BillingContractService contracts;
    @Mock BillingContractRepository repository;
    @Mock BillingInvoiceProjectionService invoices;
    @Mock BillingPayerHandoverService handovers;
    @Mock BillingContractOperationRecoveryService recovery;
    @Mock BillingPlanChangeConfirmationService confirmations;
    @Mock ApplicationEventPublisher events;
    @Mock com.mannschaft.app.billing.api.BillingCustomerJpaRepository customers;
    @Mock BillingContractPriceReconcileRequestRecorder requests;
    private BillingSubscriptionWebhookService service;
    private final UUID contractId = UUID.fromString("01999d74-5130-7000-8000-000000002355");

    @BeforeEach
    void setUp() {
        var parser = new StripeBillingPayloadParser(new ObjectMapper());
        service = new BillingSubscriptionWebhookService(provider, idempotency, contracts, repository,
                invoices, new BillingWebhookEventGate(idempotency, parser), parser, handovers,
                recovery, confirmations, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), events, customers, requests,
                org.mockito.Mockito.mock(com.mannschaft.app.billing.api.BillingCheckoutRecoveryRenewal.class),
                org.mockito.Mockito.mock(com.mannschaft.app.billing.api.CampaignCheckoutService.class), testTransactionTemplate());
    }

    @Test
    void ordinaryOwnedUpdateAcceptsTheRequestBeforeRecoveryWrites() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willReturn(true);
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        var order = inOrder(recovery, requests, events, idempotency);
        order.verify(idempotency).tryBegin("evt_1", "customer.subscription.updated", false);
        order.verify(requests).record(contractId);
        order.verify(events).publishEvent(new BillingContractPriceReconcileRequestedEvent(contractId));
        order.verify(idempotency).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
        order.verify(recovery).recoverBySubscriptionRef("sub_1");
        verifyNoInteractions(contracts, confirmations);
    }

    @Test
    void recoveryRunsAfterTheRequestHasBeenAccepted() {
        ownedEvent("cus_1");
        given(recovery.recoverBySubscriptionRef("sub_1")).willReturn(true);
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willReturn(true);
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        var order = inOrder(recovery, events);
        order.verify(events).publishEvent(new BillingContractPriceReconcileRequestedEvent(contractId));
        order.verify(recovery).recoverBySubscriptionRef("sub_1");
    }

    @Test
    void priceRequestIsRecordedBeforeAuthorizedResumeRecovery() {
        String operationRef = UUID.randomUUID().toString();
        long periodEnd = 1_800_000_000L;
        ownedEvent(new StripePaymentProvider.BillingSubscriptionWebhookEventInfo("evt_1",
                "customer.subscription.updated", false, null, null, "sub_1", "cus_1", periodEnd, operationRef));
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willReturn(true);
        given(recovery.recoverQuarantinedResumeFromWebhook("sub_1", operationRef, "cus_1", periodEnd))
                .willReturn(true);

        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();

        var order = inOrder(requests, recovery);
        order.verify(requests).record(contractId);
        order.verify(recovery).recoverQuarantinedResumeFromWebhook("sub_1", operationRef, "cus_1", periodEnd);
        verify(recovery, never()).recoverBySubscriptionRef(any());
    }

    @Test
    void duplicateDoesNotPublishAnotherPriceCheck() {
        ownedEvent("cus_1");
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verifyNoInteractions(events);
        verifyNoInteractions(requests);
        verify(recovery).recoverBySubscriptionRef("sub_1");
        verify(idempotency, never()).markProcessed(any(), any());
    }

    @Test
    void requestFailureIsRetryableBeforeAnyRecoveryWrite() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willThrow(new IllegalStateException("database unavailable"));
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verify(idempotency).markFailed("evt_1");
        verify(idempotency, never()).markProcessed(any(), any());
        verifyNoInteractions(recovery, events);
    }

    @Test
    void failureRecordingCannotHideARequestFailureFromStripe() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willThrow(new IllegalStateException("database unavailable"));
        doThrow(new IllegalStateException("failure record unavailable")).when(idempotency).markFailed("evt_1");
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(recovery, events);
    }

    @Test
    void gateDatabaseFailureIsAlsoRetryableWithoutAcceptingWork() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false))
                .willThrow(new IllegalStateException("gate unavailable"));
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(requests, recovery, events);
    }

    @Test
    void aRecoveryFailureOccursOnlyAfterTheDurableRequestWasAccepted() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willReturn(true);
        given(recovery.recoverBySubscriptionRef("sub_1")).willThrow(new IllegalStateException("recovery unavailable"));
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        var order = inOrder(requests, idempotency, recovery);
        order.verify(requests).record(contractId);
        order.verify(idempotency).markProcessed("evt_1", WebhookProcessStatus.PROCESSED);
        order.verify(recovery).recoverBySubscriptionRef("sub_1");
    }

    @Test
    void ineligibleContractSkipsTheFastPathButStillRunsRecovery() {
        ownedEvent("cus_1");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verify(requests).record(contractId);
        verifyNoInteractions(events);
        verify(recovery).recoverBySubscriptionRef("sub_1");
    }

    @Test
    void foreignSubscriptionDoesNotEnterRecoveryOrPriceChecking() {
        given(provider.constructBillingSubscriptionEvent("p", "s")).willReturn(event("cus_1"));
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isFalse();
        verifyNoInteractions(recovery, idempotency, events, requests);
    }

    @Test
    void customerMismatchIsRetryableAndDoesNotEnterRecovery() {
        ownedEvent("cus_other");
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(events, recovery);
        verify(idempotency).markFailed("evt_1");
    }

    @Test
    void aCustomerRecordFromAnotherScopeDoesNotGrantOwnership() {
        var contract = ownedEvent("cus_1");
        UUID customerId = UUID.randomUUID();
        contract.setBillingCustomerId(customerId);
        var customer = com.mannschaft.app.billing.api.BillingCustomerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(2L).status("ACTIVE").pspCustomerRef("cus_1").build();
        customer.setId(customerId);
        given(customers.findById(customerId)).willReturn(Optional.of(customer));
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        assertThatThrownBy(() -> service.handleSubscriptionEventIfBilling("p", "s"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(recovery, events);
    }

    @Test
    void anOwnedCustomerRecordCanResolveALegacyMissingCustomerReference() {
        var contract = ownedEvent("cus_1");
        UUID customerId = UUID.randomUUID();
        contract.setBillingCustomerId(customerId);
        contract.setPspCustomerRef(null);
        var customer = com.mannschaft.app.billing.api.BillingCustomerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(1L).status("ACTIVE").pspCustomerRef("cus_1").build();
        customer.setId(customerId);
        given(customers.findById(customerId)).willReturn(Optional.of(customer));
        given(idempotency.tryBegin("evt_1", "customer.subscription.updated", false)).willReturn(true);
        given(requests.record(contractId)).willReturn(true);
        assertThat(service.handleSubscriptionEventIfBilling("p", "s")).isTrue();
        verify(events).publishEvent(new BillingContractPriceReconcileRequestedEvent(contractId));
    }

    private BillingContractEntity ownedEvent(String customer) {
        return ownedEvent(event(customer));
    }

    private BillingContractEntity ownedEvent(StripePaymentProvider.BillingSubscriptionWebhookEventInfo event) {
        given(provider.constructBillingSubscriptionEvent("p", "s")).willReturn(event);
        var contract = BillingContractEntity.builder().pspSubscriptionRef("sub_1").pspCustomerRef("cus_1")
                .scopeKind(EntitlementScopeKind.USER).scopeId(1L).contractKind(ContractKind.PLAN)
                .planKey("FULL").status(ContractStatus.ACTIVE).build();
        contract.setId(contractId);
        given(repository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_1")).willReturn(Optional.of(contract));
        return contract;
    }

    private StripePaymentProvider.BillingSubscriptionWebhookEventInfo event(String customer) {
        return new StripePaymentProvider.BillingSubscriptionWebhookEventInfo("evt_1",
                "customer.subscription.updated", false, null, null, "sub_1", customer, null, null);
    }
    private static TransactionTemplate testTransactionTemplate() {
        var manager = org.mockito.Mockito.mock(PlatformTransactionManager.class);
        org.mockito.Mockito.lenient().when(manager.getTransaction(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> new org.springframework.transaction.support.SimpleTransactionStatus());
        return new TransactionTemplate(manager);
    }
}
