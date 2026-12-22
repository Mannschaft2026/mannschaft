package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingContractCard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingContractCards;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 利用者・支払先を固定したうえで、確定中の契約とStripeの世代を照合する。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
public class BillingContractPaymentMethodTransaction {
    private final BillingContractRepository contracts;
    private final BillingPayerHandoverRequestRepository handovers;
    private final ActiveContractPointerRepository active;
    private final ActiveBillingContractOperationPointerRepository operations;
    private final BillingOperationAuthorizer authorizer;
    private final BillingPaymentGateway stripe;
    private final PaymentApprovalService approvals;
    private final SecretTokenVault vault;
    private final EntityManager entityManager;
    private final StripeBillingCardSetup stripeSetup;
    private final BillingContractCardSetupAttempts setups;

    public enum Status { READY, NO_SAVED_CARD, ALREADY_APPLIED, UNAVAILABLE }

    public record Card(String brand, String last4) { }

    public record AvailableCard(String id, String brand, String last4) { }

    public record Preview(UUID contractId, EntitlementScopeKind scopeKind, Long scopeId, String productName,
                          Status status, Card currentCard, Card replacementCard, List<AvailableCard> availableCards,
                          boolean canRegisterCard) { }

    public record Prepared(UUID transactionId, String approvalContext, Preview preview) { }

    public record SetupChallenge(String setupIntentId, String clientSecret, String status) { }

    private record Snapshot(BillingContractEntity contract, BillingContractCards cards, boolean dedicated) { }

    public Preview preview(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                           UUID contractId) {
        return preview(resolve(actor, locked, payer, contractId), null, false);
    }

    public SetupChallenge startSetup(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                                     UUID contractId, UUID registrationId) {
        var snapshot = requireDedicatedSetup(resolve(actor, locked, payer, contractId));
        String customer = snapshot.contract().getPspCustomerRef();
        var attempt = setups.reserve(actor, contractId, customer, registrationId);
        var setup = attempt.setupIntentId() == null
                ? stripeSetup.create(customer, attempt.stripeRegistrationId())
                : stripeSetup.resume(attempt.setupIntentId(), customer, attempt.stripeRegistrationId());
        if (setup == null || setup.setupIntentId() == null || setup.clientSecret() == null
                || (attempt.setupIntentId() != null && !attempt.setupIntentId().equals(setup.setupIntentId()))) {
            throw required();
        }
        setups.recordIssued(actor, contractId, customer, registrationId, attempt, setup.setupIntentId());
        return new SetupChallenge(setup.setupIntentId(), setup.clientSecret(), setup.status());
    }

    public AvailableCard confirmSetup(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                                      UUID contractId, UUID registrationId, String setupIntentId) {
        var snapshot = requireDedicatedSetup(resolve(actor, locked, payer, contractId));
        String customer = snapshot.contract().getPspCustomerRef();
        var attempt = setups.require(actor, contractId, customer, registrationId);
        if (!setupIntentId.equals(attempt.setupIntentId())) {
            throw required();
        }
        var verified = stripeSetup.confirm(setupIntentId, customer, attempt.stripeRegistrationId())
                .orElseThrow(this::required);
        var selected = replacementOptions(snapshot.cards()).stream()
                .filter(card -> card.reference().equals(verified.paymentMethodId())
                        && card.brand().equals(verified.brand()) && card.last4().equals(verified.last4()))
                .findFirst().orElseThrow(this::required);
        return new AvailableCard(cardId(snapshot.contract(), selected), selected.brand(), selected.last4());
    }

    private Snapshot requireDedicatedSetup(Snapshot snapshot) {
        if (!snapshot.dedicated() || snapshot.cards() == null) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        return snapshot;
    }

    public Prepared prepare(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                            UUID contractId, String cardId) {
        var snapshot = resolve(actor, locked, payer, contractId);
        var selected = requireSelection(snapshot, cardId);
        String context = context(snapshot, selected);
        return new Prepared(approvals.prepare(binding(actor, snapshot, cardId, context)), context,
                preview(snapshot, selected, false));
    }

    public ActionBinding challenge(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                                   UUID contractId, String cardId, String context) {
        var snapshot = resolve(actor, locked, payer, contractId);
        var selected = requireSelection(snapshot, cardId);
        return requireCurrentBinding(actor, snapshot, selected, cardId, context);
    }

    public Preview apply(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                         UUID contractId, String cardId, UUID approvalId, String context) {
        var snapshot = resolve(actor, locked, payer, contractId);
        var selected = requireSavedCard(snapshot, cardId);
        if (approvalId == null) {
            throw required();
        }

        String marker = vault.hash(approvalId + "\n" + context + "\n" + cardId);
        if (selected.equals(snapshot.cards().currentCard()) && marker.equals(snapshot.cards().generation())) {
            // Stripe が受理した同一試行だけを再表示する。別の操作やセッションは再利用できない。
            approvals.requireConsumed(approvalId, binding(actor, snapshot, cardId, context));
            return preview(snapshot, selected, true);
        }
        if (selected.equals(snapshot.cards().currentCard())) {
            throw required();
        }

        ActionBinding binding = requireCurrentBinding(actor, snapshot, selected, cardId, context);
        consumeOrRetry(approvalId, binding);
        stripe.updateContractCard(snapshot.contract().getPspSubscriptionRef(), snapshot.contract().getPspCustomerRef(),
                selected.reference(), snapshot.cards().currentCard().reference(), snapshot.cards().generation(), marker);
        return preview(new Snapshot(snapshot.contract(),
                new BillingContractCards(selected, snapshot.cards().savedCards(), marker), snapshot.dedicated()), selected, true);
    }

    private void consumeOrRetry(UUID approvalId, ActionBinding binding) {
        try {
            approvals.consume(approvalId, binding);
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != PaymentApprovalErrorCode.REQUIRED) {
                throw failure;
            }
            // 候補・契約・旧カード・Stripe の世代が変わらなかった送信だけを同じキーで再試行する。
            approvals.requireConsumed(approvalId, binding);
        }
    }

    private Snapshot resolve(PaymentApprovalActor actor, LockedActor locked, SavedPaymentIdentity payer,
                             UUID contractId) {
        var contract = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(this::notFound);
        if (!actor.userId().equals(locked.id())
                || !authorizer.canManageForLockedActor(locked, contract.getScopeKind(), contract.getScopeId())) {
            throw notFound();
        }
        entityManager.refresh(contract, LockModeType.PESSIMISTIC_WRITE);
        if (contract.getDeletedAt() != null) {
            throw notFound();
        }
        if (!actor.userId().equals(contract.getPayerUserId())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (!isCurrentHandoverContract(contract) || !ownsStripeCustomer(contract, payer)) {
            return new Snapshot(contract, null, false);
        }
        return new Snapshot(contract,
                stripe.readContractCards(contract.getPspSubscriptionRef(), contract.getPspCustomerRef()).orElse(null),
                contract.getInitialCardRegistrationId() != null);
    }

    private boolean ownsStripeCustomer(BillingContractEntity contract, SavedPaymentIdentity payer) {
        if (contract.getInitialCardRegistrationId() != null) {
            return stripeSetup.ownsDedicatedCustomer(contract.getPspCustomerRef(), contract.getInitialCardRegistrationId());
        }
        return payer != null && contract.getPspCustomerRef().equals(payer.stripeCustomerId());
    }

    private boolean isCurrentHandoverContract(BillingContractEntity contract) {
        if ((contract.getScopeKind() != EntitlementScopeKind.TEAM && contract.getScopeKind() != EntitlementScopeKind.ORG)
                || contract.getStatus() != ContractStatus.ACTIVE || contract.getCancelledAt() != null
                || contract.getHandoverRequestId() == null || contract.getPspSubscriptionRef() == null
                || contract.getPspCustomerRef() == null) {
            return false;
        }
        return handovers.findById(contract.getHandoverRequestId())
                .filter(handover -> completedHandoverOwnsContract(handover, contract)).isPresent()
                && active.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(contract.getScopeKind(),
                        contract.getScopeId(), contract.getContractKind(), addonKey(contract))
                        .filter(pointer -> contract.getId().equals(pointer.getContractId())).isPresent()
                && !operations.existsById(contract.getId())
                && handovers.findByOldContractIdAndStatusNotIn(contract.getId(),
                        BillingPayerHandoverTxService.TERMINAL_STATUSES).isEmpty();
    }

    private boolean completedHandoverOwnsContract(BillingPayerHandoverRequestEntity handover,
                                                 BillingContractEntity contract) {
        return handover.getStatus() == PayerHandoverStatus.COMPLETED
                && handover.getScopeKind() == contract.getScopeKind()
                && contract.getScopeId().equals(handover.getScopeId())
                && contract.getId().equals(handover.getNewContractId())
                && contract.getPayerUserId().equals(handover.getNewPayerUserId())
                && contract.getPspSubscriptionRef().equals(handover.getPspNewSubscriptionRef());
    }

    private String addonKey(BillingContractEntity contract) {
        return contract.getContractKind() == ContractKind.PLAN ? "" : contract.getFeatureKey();
    }

    private BillingContractCard requireSavedCard(Snapshot snapshot, String cardId) {
        if (snapshot.cards() == null) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        return snapshot.cards().savedCards().stream()
                .filter(card -> cardId(snapshot.contract(), card).equals(cardId))
                .findFirst().orElseThrow(this::required);
    }

    private BillingContractCard requireSelection(Snapshot snapshot, String cardId) {
        var selected = requireSavedCard(snapshot, cardId);
        if (!replacementOptions(snapshot.cards()).contains(selected)) {
            throw required();
        }
        return selected;
    }

    private Preview preview(Snapshot snapshot, BillingContractCard selected, boolean applied) {
        var contract = snapshot.contract();
        var current = snapshot.cards() == null ? null : snapshot.cards().currentCard();
        List<AvailableCard> options = snapshot.cards() == null ? List.of() : replacementOptions(snapshot.cards()).stream()
                .map(card -> new AvailableCard(cardId(contract, card), card.brand(), card.last4())).toList();
        Status status;
        if (snapshot.cards() == null || (!applied && options.isEmpty() && snapshot.cards().savedCards().size() > 1)) {
            status = Status.UNAVAILABLE;
        } else if (applied) {
            status = Status.ALREADY_APPLIED;
        } else {
            status = options.isEmpty() ? Status.NO_SAVED_CARD : Status.READY;
        }
        return new Preview(contract.getId(), contract.getScopeKind(), contract.getScopeId(),
                BillingPayerHandoverTxService.buildDisplayName(contract), status, display(current),
                display(selected), options, snapshot.dedicated() && snapshot.cards() != null);
    }

    private List<BillingContractCard> replacementOptions(BillingContractCards cards) {
        // 同じブランド・末尾では画面で承認対象を区別できない。
        Map<Card, Integer> displayCounts = new HashMap<>();
        cards.savedCards().forEach(card -> displayCounts.merge(display(card), 1, Integer::sum));
        return cards.savedCards().stream()
                .filter(card -> !card.equals(cards.currentCard()) && displayCounts.get(display(card)) == 1).toList();
    }

    private Card display(BillingContractCard card) {
        return card == null ? null : new Card(card.brand(), card.last4());
    }

    private String cardId(BillingContractEntity contract, BillingContractCard card) {
        return vault.hash(contract.getId() + "\n" + contract.getPspCustomerRef() + "\n" + card.reference());
    }

    private String context(Snapshot snapshot, BillingContractCard selected) {
        var contract = snapshot.contract();
        return vault.hash(String.join("\n", contract.getId().toString(), Objects.toString(contract.getVersion()),
                contract.getPspSubscriptionRef(), contract.getPspCustomerRef(), contract.getHandoverRequestId().toString(),
                Objects.toString(contract.getInitialCardRegistrationId()),
                BillingPayerHandoverTxService.buildDisplayName(contract), snapshot.cards().generation(),
                Objects.toString(snapshot.cards().currentCard()), selected.toString()));
    }

    private ActionBinding requireCurrentBinding(PaymentApprovalActor actor, Snapshot snapshot,
                                                BillingContractCard selected, String cardId, String context) {
        if (!replacementOptions(snapshot.cards()).contains(selected)
                || !vault.constantTimeEquals(context(snapshot, selected), context)) {
            throw required();
        }
        return binding(actor, snapshot, cardId, context);
    }

    private ActionBinding binding(PaymentApprovalActor actor, Snapshot snapshot, String cardId, String context) {
        var contract = snapshot.contract();
        return new ActionBinding(actor.userId().toString(), actor.sessionHash(), "BILLING_CONTRACT_CARD_CHANGE",
                contract.getScopeKind() + ":" + contract.getScopeId(), contract.getId().toString(), cardId + "\n" + context);
    }

    private BusinessException notFound() {
        return new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
    }

    private BusinessException required() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
