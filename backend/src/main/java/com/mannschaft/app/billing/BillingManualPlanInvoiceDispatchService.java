package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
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

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** 永続化した承認・請求書と現在権限が一致する場合だけ、同じ支払いを一度送信する。 */
@Service
public class BillingManualPlanInvoiceDispatchService {
    private final BillingContractRepository contracts;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingOperationAuthorizer authorizer;
    private final UserRowLockService users;
    private final BillingPlanCompensationStore attempts;
    private final StripePaymentProvider stripe;
    private final EntityManager entities;
    private final TransactionTemplate transaction;

    @Autowired
    public BillingManualPlanInvoiceDispatchService(BillingContractRepository contracts,
            ActiveBillingContractOperationPointerRepository pointers, BillingOperationAuthorizer authorizer,
            UserRowLockService users, JdbcTemplate jdbc, StripePaymentProvider stripe,
            EntityManager entities, PlatformTransactionManager manager) {
        this(contracts, pointers, authorizer, users, new BillingPlanCompensationStore(jdbc), stripe, entities, manager);
    }

    BillingManualPlanInvoiceDispatchService(BillingContractRepository contracts,
            ActiveBillingContractOperationPointerRepository pointers, BillingOperationAuthorizer authorizer,
            UserRowLockService users, BillingPlanCompensationStore attempts, StripePaymentProvider stripe,
            EntityManager entities, PlatformTransactionManager manager) {
        this.contracts = contracts;
        this.pointers = pointers;
        this.authorizer = authorizer;
        this.users = users;
        this.attempts = attempts;
        this.stripe = stripe;
        this.entities = entities;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void send(long actorId, UUID approvalId, String approvedSnapshotHash, ManualPlanInvoiceTerms terms,
            PreparedManualPlanInvoice invoice) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        UUID operationId = UUID.fromString(terms.operationId());
        UUID contractId = UUID.fromString(terms.contractId());
        var expected = new BillingPlanCompensationStore.Reservation(terms.operationId(), approvalId.toString(),
                terms.contractId(), terms.customerRef(), terms.subscriptionRef(), terms.paymentMethodRef(),
                terms.amount(), terms.currency().toUpperCase(Locale.ROOT), approvedSnapshotHash);
        if (!expected.equals(attempts.readReservation(terms.operationId()))
                || attempts.findOwnedInvoice(invoice.invoiceRef(), terms.customerRef(), invoice.intentRef())
                        .filter(owned -> operationId.equals(owned.operationId())).isEmpty()) throw conflict();

        var initial = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(this::conflict);
        // 入金の署名イベントより前に送信キーを確定する。結果不明でもこの予約からは再送しない。
        if (!attempts.claimPaymentDispatch(terms.operationId(), expected.payKey())) throw conflict();
        transaction.executeWithoutResult(status -> {
            if (users.lock(actorId) != UserRowLockService.UserState.ACTIVE) throw conflict();
            authorizer.requireCanManage(actorId, initial.getScopeKind(), initial.getScopeId());
            var operation = entities.find(BillingContractOperationEntity.class, operationId, LockModeType.PESSIMISTIC_WRITE);
            if (operation == null || operation.getDeletedAt() != null || !operation.isManualPlanInvoice()
                    || operation.getKind() != BillingOperationKind.PLAN_CHANGE
                    || operation.getStatus() != BillingOperationStatus.CALLING_STRIPE
                    || operation.getActorKind() != BillingOperationActorKind.USER
                    || !Objects.equals(operation.getContractId(), contractId)
                    || !Objects.equals(operation.getCreatedBy(), actorId)
                    || !Objects.equals(operation.getStripeSubscriptionRef(), terms.subscriptionRef())) throw conflict();
            var contract = contracts.findByIdForUpdate(contractId)
                    .filter(locked -> locked.getStatus() == ContractStatus.ACTIVE && locked.getCancelledAt() == null
                            && locked.getScopeKind() == initial.getScopeKind()
                            && Objects.equals(locked.getScopeId(), initial.getScopeId())
                            && Objects.equals(locked.getBillingCustomerId(), operation.getBillingCustomerId())
                            && Objects.equals(locked.getPspCustomerRef(), terms.customerRef())
                            && Objects.equals(locked.getPspSubscriptionRef(), terms.subscriptionRef()))
                    .orElseThrow(this::conflict);
            pointers.findById(contract.getId()).filter(pointer -> operationId.equals(pointer.getOperationId()))
                    .orElseThrow(this::conflict);
            stripe.payManualPlanInvoice(terms, invoice);
        });
    }

    private BusinessException conflict() {
        return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
    }
}
