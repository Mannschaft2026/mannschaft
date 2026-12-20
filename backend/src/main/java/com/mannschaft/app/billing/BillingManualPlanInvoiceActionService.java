package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.billing.api.BillingPlanApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceAction;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 未公開。元の承認者が同じ請求書で必要になったカード追加認証を確認する。 */
@Service
class BillingManualPlanInvoiceActionService {
    private final BillingContractRepository contracts;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingOperationAuthorizer authorizer;
    private final UserRowLockService users;
    private final BillingPlanApprovalService approvals;
    private final BillingContractChangeRepository changes;
    private final BillingPlanCompensationStore attempts;
    private final StripePaymentProvider stripe;
    private final EntityManager entities;
    private final Clock clock;
    private final TransactionTemplate transaction;

    @Autowired
    BillingManualPlanInvoiceActionService(BillingContractRepository contracts,
            ActiveBillingContractOperationPointerRepository pointers, BillingOperationAuthorizer authorizer,
            UserRowLockService users, BillingPlanApprovalService approvals, BillingContractChangeRepository changes,
            JdbcTemplate jdbc, StripePaymentProvider stripe, EntityManager entities, Clock clock,
            PlatformTransactionManager manager) {
        this(contracts, pointers, authorizer, users, approvals, changes,
                new BillingPlanCompensationStore(jdbc), stripe, entities, clock, manager);
    }

    BillingManualPlanInvoiceActionService(BillingContractRepository contracts,
            ActiveBillingContractOperationPointerRepository pointers, BillingOperationAuthorizer authorizer,
            UserRowLockService users, BillingPlanApprovalService approvals, BillingContractChangeRepository changes,
            BillingPlanCompensationStore attempts, StripePaymentProvider stripe, EntityManager entities, Clock clock,
            PlatformTransactionManager manager) {
        this.contracts = contracts;
        this.pointers = pointers;
        this.authorizer = authorizer;
        this.users = users;
        this.approvals = approvals;
        this.changes = changes;
        this.attempts = attempts;
        this.stripe = stripe;
        this.entities = entities;
        this.clock = clock;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Optional<ManualPlanInvoiceAction> findAction(PaymentApprovalActor actor, UUID contractId, UUID operationId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (actor == null || actor.userId() == null || actor.sessionHash() == null || actor.sessionHash().isBlank()
                || contractId == null || operationId == null) throw conflict();
        Target target = readTarget(actor, contractId, operationId);
        // Stripe GET 中はDBロックを保持しない。権限と承認を返却直前に再照合する。
        return stripe.findManualPlanInvoiceAction(target.terms(), target.invoice(), target.expiresAt())
                .filter(action -> action.expiresAt().equals(target.expiresAt())
                        && target.equals(readTarget(actor, contractId, operationId))
                        && target.expiresAt().isAfter(clock.instant()));
    }

    private Target readTarget(PaymentApprovalActor actor, UUID contractId, UUID operationId) {
        var current = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(BillingManualPlanInvoiceActionService::conflict);
        return transaction.execute(status -> {
            if (users.lock(actor.userId()) != UserRowLockService.UserState.ACTIVE) throw conflict();
            authorizer.requireCanManage(actor.userId(), current.getScopeKind(), current.getScopeId());
            var operation = entities.find(BillingContractOperationEntity.class, operationId, LockModeType.PESSIMISTIC_WRITE);
            if (operation == null || operation.getDeletedAt() != null || !operation.isManualPlanInvoice()
                    || operation.getKind() != BillingOperationKind.PLAN_CHANGE || !awaitingStripe(operation)
                    || operation.getActorKind() != BillingOperationActorKind.USER
                    || !Objects.equals(operation.getCreatedBy(), actor.userId())
                    || !Objects.equals(operation.getContractId(), contractId)) throw conflict();
            var contract = contracts.findByIdForUpdate(contractId)
                    .filter(locked -> locked.getStatus() == ContractStatus.ACTIVE && locked.getCancelledAt() == null
                            && locked.getScopeKind() == current.getScopeKind() && Objects.equals(locked.getScopeId(), current.getScopeId())
                            && Objects.equals(locked.getBillingCustomerId(), operation.getBillingCustomerId())
                            && Objects.equals(locked.getPspSubscriptionRef(), operation.getStripeSubscriptionRef()))
                    .orElseThrow(BillingManualPlanInvoiceActionService::conflict);
            pointers.findById(contractId).filter(pointer -> operationId.equals(pointer.getOperationId()))
                    .orElseThrow(BillingManualPlanInvoiceActionService::conflict);
            var change = changes.findByOperationIdAndDeletedAtIsNull(operationId)
                    .orElseThrow(BillingManualPlanInvoiceActionService::conflict);
            if (!Objects.equals(change.getContractId(), contractId)
                    || !Objects.equals(change.getCreatedBy(), actor.userId())
                    || !Objects.equals(change.getBillingCustomerId(), contract.getBillingCustomerId())
                    || change.getKind() != BillingContractChangeKind.UPGRADE
                    || change.getStatus() != BillingContractChangeStatus.PENDING_PAYMENT) throw conflict();
            return approvedTarget(actor, contract, operationId, change);
        });
    }

    private Target approvedTarget(PaymentApprovalActor actor, BillingContractEntity contract, UUID operationId,
                                  BillingContractChangeEntity change) {
        var approval = approvals.requireConsumedManualInvoiceApproval(actor, contract, change.getId());
        var approved = approval.details();
        if (!Objects.equals(approved.stripeCustomer(), contract.getPspCustomerRef())
                || !Objects.equals(approved.subscription(), contract.getPspSubscriptionRef())
                || !Objects.equals(approved.subscription(), change.getStripeSubscriptionRef())
                || !Objects.equals(approved.fromPlan(), contract.getPlanKey())
                || !Objects.equals(approved.fromPlan(), change.getFromPlanKey())
                || !Objects.equals(approved.toPlan(), change.getToPlanKey())
                || !Objects.equals(approved.fromBand(), change.getFromPriceBandVersionId())
                || !Objects.equals(approved.toBand(), change.getToPriceBandVersionId())
                || !Objects.equals(approved.payer(), contract.getPayerUserId())) throw conflict();
        var reservation = new BillingPlanCompensationStore.Reservation(operationId.toString(), approval.approvalId().toString(),
                contract.getId().toString(), approved.stripeCustomer(), approved.subscription(), approved.paymentMethod(),
                approved.initialAmount(), approved.currency(), approval.detailsSeal());
        var invoice = attempts.findDispatchedInvoice(reservation)
                .filter(saved -> saved.invoiceRef().equals(change.getStripeInvoiceRef()))
                .orElseThrow(BillingManualPlanInvoiceActionService::conflict);
        var terms = new ManualPlanInvoiceTerms(reservation.operationId(), reservation.contract(), reservation.customer(),
                reservation.subscription(), reservation.paymentMethod(), reservation.currency(), reservation.amount(),
                approved.amountExcludingTax(), approved.taxAmount(), approved.lines());
        if (!approval.expiresAt().isAfter(clock.instant())) throw conflict();
        return new Target(terms, invoice, approval.expiresAt());
    }

    private static boolean awaitingStripe(BillingContractOperationEntity operation) {
        return operation.getStatus() == BillingOperationStatus.CALLING_STRIPE
                || operation.getStatus() == BillingOperationStatus.RECONCILIATION_REQUIRED
                    && "MANUAL_PLAN_OUTCOME_UNKNOWN".equals(operation.getErrorCode());
    }

    private static BusinessException conflict() {
        return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
    }

    private record Target(ManualPlanInvoiceTerms terms, PreparedManualPlanInvoice invoice, Instant expiresAt) { }
}
