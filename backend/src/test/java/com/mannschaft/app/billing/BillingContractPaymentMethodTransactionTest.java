package com.mannschaft.app.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingContractPaymentMethodTransaction.Status;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingContractCard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingContractCards;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BillingContractPaymentMethodTransactionTest {
    private final UUID contractId = UUID.randomUUID();
    private final UUID handoverId = UUID.randomUUID();
    private final UUID approvalId = UUID.randomUUID();
    private final PaymentApprovalActor actor = new PaymentApprovalActor(21L, "session");
    private final LockedActor locked = mock(LockedActor.class);
    private final SavedPaymentIdentity saved = new SavedPaymentIdentity("cus_payer", "pm_default_elsewhere");
    private final BillingContractCard oldCard = new BillingContractCard("pm_a", "visa", "4242");
    private final BillingContractCard newCard = new BillingContractCard("pm_b", "mastercard", "4444");

    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final BillingPayerHandoverRequestRepository handovers = mock(BillingPayerHandoverRequestRepository.class);
    private final ActiveContractPointerRepository active = mock(ActiveContractPointerRepository.class);
    private final ActiveBillingContractOperationPointerRepository operations =
            mock(ActiveBillingContractOperationPointerRepository.class);
    private final BillingOperationAuthorizer authorizer = mock(BillingOperationAuthorizer.class);
    private final BillingPaymentGateway stripe = mock(BillingPaymentGateway.class);
    private final PaymentApprovalService approvals = mock(PaymentApprovalService.class);
    private final StripeBillingCardSetup stripeSetup = mock(StripeBillingCardSetup.class);
    private final BillingContractCardSetupAttempts setups = mock(BillingContractCardSetupAttempts.class);
    private final SecretTokenVault vault = new SecretTokenVault();
    private final BillingContractPaymentMethodTransaction transaction = new BillingContractPaymentMethodTransaction(
            contracts, handovers, active, operations, authorizer, stripe, approvals, vault, mock(EntityManager.class),
            stripeSetup, setups);
    private final BillingContractEntity contract = BillingContractEntity.builder()
            .payerUserId(21L).status(ContractStatus.ACTIVE).scopeKind(EntitlementScopeKind.TEAM).scopeId(7L)
            .contractKind(ContractKind.PLAN).planKey("TEAM_PLUS").version(0L)
            .handoverRequestId(handoverId).pspSubscriptionRef("sub_current").pspCustomerRef("cus_payer").build();

    @BeforeEach
    void setUp() {
        contract.setId(contractId);
        when(locked.id()).thenReturn(21L);
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        when(authorizer.canManageForLockedActor(locked, EntitlementScopeKind.TEAM, 7L)).thenReturn(true);
        when(handovers.findById(handoverId)).thenReturn(Optional.of(BillingPayerHandoverRequestEntity.builder()
                .status(PayerHandoverStatus.COMPLETED).scopeKind(EntitlementScopeKind.TEAM).scopeId(7L)
                .newContractId(contractId).newPayerUserId(21L).pspNewSubscriptionRef("sub_current").build()));
        when(active.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                EntitlementScopeKind.TEAM, 7L, ContractKind.PLAN, ""))
                .thenReturn(Optional.of(ActiveContractPointerEntity.builder().contractId(contractId).build()));
        when(stripe.readContractCards("sub_current", "cus_payer")).thenReturn(
                Optional.of(new BillingContractCards(oldCard, List.of(oldCard, newCard), "generation_a")));
        when(approvals.prepare(any(ActionBinding.class))).thenReturn(approvalId);
    }

    @Test
    void dedicatedContractRegistersInsideItsCustomerWithoutChangingAnyDefault() {
        var initialRegistration = UUID.randomUUID();
        var request = UUID.randomUUID();
        var stripeRegistration = UUID.randomUUID();
        contract.setInitialCardRegistrationId(initialRegistration);
        when(stripeSetup.ownsDedicatedCustomer("cus_payer", initialRegistration)).thenReturn(true);
        when(setups.reserve(actor, contractId, "cus_payer", request)).thenReturn(
                new BillingContractCardSetupAttempts.Attempt(stripeRegistration, null));
        when(stripeSetup.create("cus_payer", stripeRegistration)).thenReturn(
                new com.mannschaft.app.payment.stripe.StripePaymentProvider.SetupIntentInfo(
                        "seti_new", "seti_new_secret", "requires_payment_method"));

        assertThat(transaction.preview(actor, locked, null, contractId).canRegisterCard()).isTrue();
        assertThat(transaction.startSetup(actor, locked, null, contractId, request).clientSecret())
                .isEqualTo("seti_new_secret");

        when(setups.require(actor, contractId, "cus_payer", request)).thenReturn(
                new BillingContractCardSetupAttempts.Attempt(stripeRegistration, "seti_new"));
        when(stripeSetup.confirm("seti_new", "cus_payer", stripeRegistration)).thenReturn(
                Optional.of(new StripeBillingCardSetup.VerifiedCard("pm_b", "mastercard", "4444")));

        assertThat(transaction.confirmSetup(actor, locked, null, contractId, request, "seti_new").last4())
                .isEqualTo("4444");
        assertThatThrownBy(() -> transaction.confirmSetup(actor, locked, null, contractId, request, "seti_foreign"))
                .isInstanceOf(BusinessException.class);
        verify(stripeSetup, never()).confirm(eq("seti_foreign"), any(), any());
        verify(stripe, never()).updateContractCard(any(), any(), any(), any(), any(), any());
        verify(approvals, never()).consume(any(), any());
    }

    @Test
    void missingDedicatedProofNeverFallsBackToPersonalCustomer() {
        var initialRegistration = UUID.randomUUID();
        contract.setInitialCardRegistrationId(initialRegistration);

        assertThat(transaction.preview(actor, locked, saved, contractId).status()).isEqualTo(Status.UNAVAILABLE);
        assertThatThrownBy(() -> transaction.startSetup(actor, locked, saved, contractId, UUID.randomUUID()))
                .isInstanceOf(BusinessException.class);
        verify(stripe, never()).readContractCards(any(), any());
        verify(stripeSetup, never()).create(any(), any());
    }

    @Test
    void legacyContractUsesCurrentOwnerButCannotRegisterThroughDedicatedRoute() {
        assertThat(transaction.preview(actor, locked, saved, contractId).canRegisterCard()).isFalse();
        assertThatThrownBy(() -> transaction.startSetup(actor, locked, saved, contractId, UUID.randomUUID()))
                .isInstanceOf(BusinessException.class);
        verify(stripeSetup, never()).create(any(), any());
    }

    @Test
    void savedCardIsSelectedForOnlyThisContractAndReceiptRetriesDoNotWrite() {
        var preview = transaction.preview(actor, locked, saved, contractId);
        assertThat(preview.status()).isEqualTo(Status.READY);
        assertThat(preview.currentCard().last4()).isEqualTo("4242");
        var selection = preview.availableCards().getFirst();
        assertThat(selection.id()).doesNotContain("pm_");

        var prepared = transaction.prepare(actor, locked, saved, contractId, selection.id());
        assertThat(prepared.preview().replacementCard().last4()).isEqualTo("4444");
        var replacement = transaction.apply(actor, locked, saved, contractId, selection.id(),
                prepared.transactionId(), prepared.approvalContext());
        assertThat(replacement.status()).isEqualTo(Status.ALREADY_APPLIED);
        assertThat(replacement.currentCard().last4()).isEqualTo("4444");
        verify(approvals).consume(eq(approvalId), any(ActionBinding.class));
        verify(stripe).updateContractCard(eq("sub_current"), eq("cus_payer"), eq("pm_b"),
                eq("pm_a"), eq("generation_a"), any());

        var appliedMarker = vault.hash(approvalId + "\n" + prepared.approvalContext() + "\n" + selection.id());
        when(stripe.readContractCards("sub_current", "cus_payer")).thenReturn(
                Optional.of(new BillingContractCards(newCard, List.of(oldCard, newCard), appliedMarker)));
        assertThat(transaction.apply(actor, locked, saved, contractId, selection.id(), approvalId,
                prepared.approvalContext()).currentCard().last4()).isEqualTo("4444");
        verify(approvals).requireConsumed(eq(approvalId), any(ActionBinding.class));
        verify(stripe).updateContractCard(eq("sub_current"), eq("cus_payer"), eq("pm_b"),
                eq("pm_a"), eq("generation_a"), any());
    }

    @Test
    void changedStripeStateRequiresFreshApproval() {
        var cardId = transaction.preview(actor, locked, saved, contractId).availableCards().getFirst().id();
        var prepared = transaction.prepare(actor, locked, saved, contractId, cardId);
        when(stripe.readContractCards("sub_current", "cus_payer")).thenReturn(
                Optional.of(new BillingContractCards(oldCard, List.of(oldCard, newCard), "generation_changed")));
        assertThatThrownBy(() -> transaction.apply(actor, locked, saved, contractId, cardId, approvalId,
                prepared.approvalContext())).isInstanceOf(BusinessException.class);
        verify(approvals, never()).consume(any(), any());
        verify(stripe, never()).updateContractCard(any(), any(), any(), any(), any(), any());
    }

    @Test
    void cardsWithIdenticalVisibleDetailsCannotBeApproved() {
        var indistinguishable = new BillingContractCard("pm_other", "mastercard", "4444");
        when(stripe.readContractCards("sub_current", "cus_payer")).thenReturn(
                Optional.of(new BillingContractCards(oldCard, List.of(oldCard, newCard, indistinguishable),
                        "generation_a")));
        var preview = transaction.preview(actor, locked, saved, contractId);
        assertThat(preview.availableCards()).isEmpty();
        assertThat(preview.status()).isEqualTo(Status.UNAVAILABLE);
        verify(approvals, never()).prepare(any());
    }

    @Test
    void approvalBindingUsesOnlyTheSessionThatPreparedTheSelection() {
        var cardId = transaction.preview(actor, locked, saved, contractId).availableCards().getFirst().id();
        var prepared = transaction.prepare(actor, locked, saved, contractId, cardId);
        var first = transaction.challenge(actor, locked, saved, contractId, cardId, prepared.approvalContext());
        var differentSession = new PaymentApprovalActor(actor.userId(), "new-session");
        var second = transaction.challenge(differentSession, locked, saved, contractId, cardId,
                prepared.approvalContext());
        assertThat(first.session()).isEqualTo("session");
        assertThat(second.session()).isEqualTo("new-session");
        assertThat(first).isNotEqualTo(second);
        assertThat(first.actionKey()).isEqualTo(contractId.toString());
        assertThat(first.scope()).isEqualTo("TEAM:7");
    }

    @Test
    void foreignScopeOrPastContractCannotReadStripe() {
        when(authorizer.canManageForLockedActor(locked, EntitlementScopeKind.TEAM, 7L)).thenReturn(false);
        assertThatThrownBy(() -> transaction.preview(actor, locked, saved, contractId))
                .isInstanceOf(BusinessException.class);
        when(authorizer.canManageForLockedActor(locked, EntitlementScopeKind.TEAM, 7L)).thenReturn(true);
        contract.setStatus(ContractStatus.CANCELLED);
        assertThat(transaction.preview(actor, locked, saved, contractId).status()).isEqualTo(Status.UNAVAILABLE);
        verify(stripe, never()).readContractCards(any(), any());
    }
}
