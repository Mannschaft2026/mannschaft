package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 現役ADMINが、当該引継ぎのためだけにStripeへカードを登録する。 */
@Service
public class BillingHandoverCardRegistration {
    private static final Duration SETUP_LIFETIME = Duration.ofMinutes(15);
    private static final String OPERATION = "BILLING_HANDOVER_CARD_SETUP";

    private final BillingPayerHandoverActorOperations handovers;
    private final BillingHandoverCardSetupRepository setups;
    private final PaymentApprovalService approvals;
    private final BillingHandoverCardEvidence evidence;
    private final StripeBillingCardSetup stripe;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public BillingHandoverCardRegistration(BillingPayerHandoverActorOperations handovers,
                                           BillingHandoverCardSetupRepository setups,
                                           PaymentApprovalService approvals,
                                           BillingHandoverCardEvidence evidence,
                                           StripeBillingCardSetup stripe,
                                           @Qualifier("wallClock") Clock clock,
                                           PlatformTransactionManager transactionManager) {
        this.handovers = handovers;
        this.setups = setups;
        this.approvals = approvals;
        this.evidence = evidence;
        this.stripe = stripe;
        this.clock = clock;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Started(UUID registrationId, String clientSecret, String status) {
        @Override
        public String toString() {
            return "Started[registrationId=" + registrationId + ", status=" + status + "]";
        }
    }

    public record RegisteredCard(UUID registrationId, String customerId, String paymentMethodId, String brand, String last4) { }

    private record Target(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) { }

    public ActionBinding binding(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var target = new Target(kind, scopeId, handoverId, actor);
        return withActor(target, locked -> binding(target, validate(target, locked)));
    }

    public Started start(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor,
                         UUID approvalId) {
        if (approvalId == null) throw approvalRequired();
        var target = new Target(kind, scopeId, handoverId, actor);
        return withActor(target, locked -> {
            UUID contractId = validate(target, locked);
            var setup = transaction.execute(status -> reserve(target, approvalId, contractId));

            // 発行に失敗しても、同じ永続化済み試行のStripe冪等キーからだけ再開する。
            String customerId = ensureCustomer(setup);
            var intent = setup.getSetupIntentId() == null
                    ? stripe.create(customerId, approvalId)
                    : stripe.resume(setup.getSetupIntentId(), customerId, approvalId);
            if (setup.getSetupIntentId() == null) {
                recordStripeSetup(setup, customerId, intent.setupIntentId());
            }
            validate(target, locked);
            requireBound(target, setup);
            return new Started(approvalId, intent.clientSecret(), intent.status());
        });
    }

    private String ensureCustomer(BillingHandoverCardSetupEntity setup) {
        if (setup.getStripeCustomerId() != null) return setup.getStripeCustomerId();
        String customerId = stripe.createCustomer(setup.getApprovalId());
        recordStripeSetup(setup, customerId, null);
        return customerId;
    }

    private void recordStripeSetup(BillingHandoverCardSetupEntity setup, String customerId, String intentId) {
        transaction.executeWithoutResult(status -> {
            setup.recordStripeSetup(customerId, intentId);
            setups.save(setup);
        });
    }

    private BillingHandoverCardSetupEntity reserve(Target target, UUID approvalId, UUID contractId) {
        var existing = setups.findByApprovalId(approvalId);
        if (existing.isPresent()) {
            return requireBound(target, existing.get());
        }
        approvals.consume(approvalId, binding(target, contractId));
        return setups.save(new BillingHandoverCardSetupEntity(approvalId, target.handoverId(), target.actor().userId(),
                target.actor().sessionHash(), clock.instant().plus(SETUP_LIFETIME)));
    }

    public RegisteredCard confirm(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor,
                                  UUID registrationId) {
        var target = new Target(kind, scopeId, handoverId, actor);
        return withActor(target, locked -> {
            validate(target, locked);
            var setup = transaction.execute(status -> setups.findByApprovalId(registrationId)
                    .map(row -> requireBound(target, row)).orElseThrow(this::approvalRequired));
            if (setup.getSetupIntentId() == null || !stripe.ownsDedicatedCustomer(setup.getStripeCustomerId(), registrationId)) {
                throw approvalRequired();
            }
            var card = stripe.confirm(setup.getSetupIntentId(), setup.getStripeCustomerId(), registrationId)
                    .orElseThrow(this::approvalRequired);
            validate(target, locked);
            requireBound(target, setup);
            if (setup.getConfirmedAt() == null) {
                transaction.executeWithoutResult(status -> {
                    setup.confirm(card.paymentMethodId(), card.brand(), card.last4(), clock.instant());
                    setups.save(setup);
                });
            } else if (!card.paymentMethodId().equals(setup.getPaymentMethodId())) {
                throw approvalRequired();
            }
            return BillingHandoverCardEvidence.registered(setup);
        });
    }

    public Optional<RegisteredCard> findConfirmed(EntitlementScopeKind kind, Long scopeId, UUID handoverId,
                                                  PaymentApprovalActor actor) {
        var target = new Target(kind, scopeId, handoverId, actor);
        return withActor(target, locked -> {
            validate(target, locked);
            return transaction.execute(status -> evidence.findConfirmed(handoverId, actor));
        });
    }

    private BillingHandoverCardSetupEntity requireBound(Target target, BillingHandoverCardSetupEntity setup) {
        if (!target.handoverId().equals(setup.getHandoverId()) || !target.actor().userId().equals(setup.getUserId())
                || !target.actor().sessionHash().equals(setup.getSessionHash()) || !setup.getExpiresAt().isAfter(clock.instant())) {
            throw approvalRequired();
        }
        return setup;
    }

    private UUID validate(Target target, LockedActor actor) {
        return handovers.validateCardRegistration(target.kind(), target.scopeId(), target.handoverId(), actor);
    }

    private <T> T withActor(Target target, Function<LockedActor, T> operation) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        return handovers.withCardRegistrationActor(target.kind(), target.scopeId(), target.handoverId(),
                target.actor().userId(), operation);
    }

    private ActionBinding binding(Target target, UUID oldContractId) {
        return new ActionBinding(target.actor().userId().toString(), target.actor().sessionHash(), OPERATION,
                target.kind().name() + ":" + target.scopeId(), target.handoverId().toString(), oldContractId.toString());
    }

    private BusinessException approvalRequired() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
