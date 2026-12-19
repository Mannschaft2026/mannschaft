package com.mannschaft.app.billing;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.billing.api.dto.BillingPlanChangeCancellationResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 未確定アップグレードの取消。元 operation → 契約 → change の順でロックする。
 * Stripe の読み書きは予約・決着トランザクションの外で行う。
 * 元 PLAN_CHANGE の pointer は、支払いまたは照合済みの確定失敗まで保持する。
 */
@Service
public class BillingPlanChangeCancellationService {
    private static final Set<BillingContractChangeStatus> PENDING = Set.of(
            BillingContractChangeStatus.PENDING_PAYMENT, BillingContractChangeStatus.REQUIRES_ACTION);
    static final String PROVIDER_UNCOLLECTIBLE = "PROVIDER_INVOICE_UNCOLLECTIBLE";
    private static final String PAYMENT_WON = "PLAN_CHANGE_PAYMENT_WON";

    private final BillingContractChangeRepository changes;
    private final BillingContractOperationRepository operations;
    private final ActiveBillingContractOperationPointerRepository pointers;
    private final BillingContractRepository contracts;
    private final BillingAccessGuard accessGuard;
    private final BillingOperationAuthorizer operationAuthorizer;
    private final BillingPlanChangeGateway gateway;
    private final AuditLogService auditLog;
    private final EntityManager entityManager;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public BillingPlanChangeCancellationService(
            BillingContractChangeRepository changes, BillingContractOperationRepository operations,
            ActiveBillingContractOperationPointerRepository pointers, BillingContractRepository contracts,
            BillingAccessGuard accessGuard, BillingOperationAuthorizer operationAuthorizer,
            BillingPlanChangeGateway gateway, AuditLogService auditLog,
            EntityManager entityManager, Clock clock, PlatformTransactionManager transactionManager) {
        this.changes = changes;
        this.operations = operations;
        this.pointers = pointers;
        this.contracts = contracts;
        this.accessGuard = accessGuard;
        this.operationAuthorizer = operationAuthorizer;
        this.gateway = gateway;
        this.auditLog = auditLog;
        this.entityManager = entityManager;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 冪等応答の再送前にも現行の契約管理権限と対象 change の契約を照合する。 */
    public void authorize(long actorId, UUID contractId, UUID changeId) {
        BillingContractEntity contract = contracts.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (!accessGuard.canManageByActorId(actorId, contract.getScopeKind(), contract.getScopeId())) {
            throw new BusinessException(accessGuard.isScopeMember(
                    actorId, contract.getScopeKind(), contract.getScopeId())
                    ? EntitlementErrorCode.SCOPE_FORBIDDEN : EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        changes.findByIdAndDeletedAtIsNull(changeId).filter(c -> contractId.equals(c.getContractId()))
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
    }

    /** 取消 operation を永続化し、その同じ operation を Stripe 再試行にも用いる。 */
    public BillingPlanChangeCancellationResponse cancel(
            long actorId, UUID contractId, UUID changeId, long version, String requestHash) {
        authorize(actorId, contractId, changeId);
        UUID operationId = transaction.execute(tx -> prepare(actorId, contractId, changeId, version, requestHash));
        return process(Objects.requireNonNull(operationId)).response();
    }

    /** 停止窓の回収。HTTP の開始者・冪等キーによらず永続した取消を再開する。 */
    public BillingPlanChangeCancellationStatus recover(UUID operationId) {
        return process(operationId).settledStatus();
    }

    private UUID prepare(long actorId, UUID contractId, UUID changeId, long version, String requestHash) {
        BillingContractEntity scopedContract = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow();
        // 解除側と共通のユーザー行を最初にロックし、先にcommitした権限解除を取り込む。
        operationAuthorizer.requireCanManage(actorId, scopedContract.getScopeKind(), scopedContract.getScopeId());
        BillingContractChangeEntity initial = changes.findByIdAndDeletedAtIsNull(changeId).orElseThrow();
        BillingContractOperationEntity original = lockOperation(initial.getOperationId());
        BillingContractEntity contract = entityManager.find(
                BillingContractEntity.class, contractId, LockModeType.PESSIMISTIC_WRITE);
        entityManager.refresh(contract);
        BillingContractChangeEntity change = lockChange(changeId);
        BillingContractOperationEntity existing = cancellation(changeId);
        if (existing != null) {
            return existing.getId();
        }
        if (!contractId.equals(change.getContractId())
                || change.getKind() != BillingContractChangeKind.UPGRADE
                || !PENDING.contains(change.getStatus())
                || original == null || original.getKind() != BillingOperationKind.PLAN_CHANGE
                || original.isManualPlanInvoice()
                || !contractId.equals(original.getContractId())
                || !Objects.equals(change.getBillingCustomerId(), original.getBillingCustomerId())
                || !Objects.equals(change.getStripeSubscriptionRef(), contract.getPspSubscriptionRef())
                || !Objects.equals(original.getStripeSubscriptionRef(), contract.getPspSubscriptionRef())
                || original.getStatus() != BillingOperationStatus.CALLING_STRIPE
                || !Objects.equals(contract.getVersion(), version)
                || pointers.findById(contractId).filter(p -> original.getId().equals(p.getOperationId())).isEmpty()) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        BillingContractOperationEntity operation = BillingContractOperationEntity.builder()
                .contractId(contractId).targetChangeId(changeId).billingCustomerId(change.getBillingCustomerId())
                .organizationId(original.getOrganizationId()).kind(BillingOperationKind.PLAN_CHANGE_VOID)
                .status(BillingOperationStatus.CALLING_STRIPE).step(BillingOperationStep.STRIPE_VOID_PLAN_CHANGE)
                .cancellationStatus(BillingPlanChangeCancellationStatus.PROCESSING)
                .idempotencyKey(UUID.randomUUID().toString()).requestHash(requestHash)
                .stripeSubscriptionRef(change.getStripeSubscriptionRef()).version(0L)
                .actorKind(BillingOperationActorKind.USER).createdBy(actorId).build();
        entityManager.persist(operation);
        operation.setIdempotencyKey(operation.getId().toString());
        // 古い recovery が取得済みの観測結果で元リースを解放できないよう世代を進める。
        original.setVersion(original.getVersion() + 1);
        original.setUpdatedAt(clock.instant());
        contract.setVersion(contract.getVersion() + 1);
        entityManager.flush();
        audit(AuditEventType.BILLING_PLAN_CHANGE_CANCEL_REQUESTED, contract, change, operation, "REQUESTED");
        return operation.getId();
    }

    private ProcessResult process(UUID operationId) {
        BillingPlanChangeCancellationStatus settledStatus = null;
        Inspection inspection = transaction.execute(tx -> inspection(operationId));
        if (inspection == null || inspection.finished()) {
            return new ProcessResult(response(operationId), null);
        }
        if (blank(inspection.invoiceRef()) || blank(inspection.subscriptionRef()) || blank(inspection.customerRef())) {
            retryRequired(operationId);
            return new ProcessResult(response(operationId), null);
        }
        PlanChangeInvoiceSnapshot snapshot;
        try {
            snapshot = gateway.inspectCancellation(inspection.subscriptionRef(), inspection.invoiceRef());
        } catch (RuntimeException e) {
            retryRequired(operationId);
            return new ProcessResult(response(operationId), null);
        }
        if (!matches(inspection, snapshot)) {
            retryRequired(operationId);
        } else if (paymentObserved(snapshot)) {
            observePaid(operationId);
        } else if (isDefinitivelyUncollectible(snapshot)) {
            settledStatus = transaction.execute(tx -> finish(operationId, inspection, Settlement.UNCOLLECTIBLE));
        } else if ("open".equals(snapshot.status())) {
            PlanChangeInvoiceSnapshot result;
            try {
                result = gateway.voidPendingChange(
                        inspection.subscriptionRef(), inspection.invoiceRef(), inspection.customerRef(),
                        BillingContractOperationSagaService.stripeIdempotencyKeyOf(operationId));
            } catch (RuntimeException e) {
                // 外部応答喪失だけを回収へ委ねる。DB・監査失敗を成功応答へ変換しない。
                retryRequired(operationId);
                return new ProcessResult(response(operationId), null);
            }
            if (matches(inspection, result) && "void".equals(result.status()) && result.userVoidConfirmed()) {
                settledStatus = transaction.execute(tx -> finish(operationId, inspection, Settlement.USER_VOID));
            } else if (matches(inspection, result) && paymentObserved(result)) {
                observePaid(operationId);
            } else {
                retryRequired(operationId);
            }
        } else {
            // 既に void でも誰の操作かは推測しない。invoice.voided の request の帰属を待つ。
            retryRequired(operationId);
        }
        return new ProcessResult(response(operationId), settledStatus);
    }

    private boolean paymentObserved(PlanChangeInvoiceSnapshot snapshot) {
        return "paid".equals(snapshot.status()) || "succeeded".equals(snapshot.paymentIntentStatus());
    }

    static boolean isDefinitivelyUncollectible(PlanChangeInvoiceSnapshot snapshot) {
        String intentStatus = snapshot.paymentIntentStatus();
        return "subscription_update".equals(snapshot.billingReason()) && "uncollectible".equals(snapshot.status())
                && !snapshot.pendingUpdatePresent()
                && (intentStatus == null || "requires_payment_method".equals(intentStatus) || "canceled".equals(intentStatus));
    }

    private Inspection inspection(UUID operationId) {
        BillingContractOperationEntity operation = operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow();
        BillingContractChangeEntity change = changes.findByIdAndDeletedAtIsNull(operation.getTargetChangeId())
                .orElseThrow();
        BillingContractEntity contract = contracts.findByIdAndDeletedAtIsNull(operation.getContractId()).orElseThrow();
        return new Inspection(change.getStripeInvoiceRef(), change.getStripeSubscriptionRef(),
                contract.getPspCustomerRef(), BillingOperationTransitions.isTerminal(operation.getStatus())
                        || operation.getCancellationStatus() == BillingPlanChangeCancellationStatus.PAID);
    }

    /** 元 operation のロック下から webhook の確定と同じ物理トランザクションで呼ぶ。 */
    void paid(BillingContractChangeEntity change) {
        BillingContractOperationEntity operation = cancellation(change.getId());
        if (operation == null || BillingOperationTransitions.isTerminal(operation.getStatus())) {
            return;
        }
        operation.setCancellationStatus(BillingPlanChangeCancellationStatus.PAID);
        terminal(operation, BillingOperationStatus.FAILED, PAYMENT_WON);
        audit(AuditEventType.BILLING_PLAN_CHANGE_CANCEL_SETTLED, contracts.findById(change.getContractId()).orElseThrow(),
                change, operation, PAYMENT_WON);
    }

    /** pending invoice.paid では権利を切り替えず、取消だけを支払先行として閉じる。 */
    void acknowledgePaid(BillingContractChangeEntity change, String invoiceRef) {
        lockOperation(change.getOperationId());
        BillingContractChangeEntity locked = lockChange(change.getId());
        if (invoiceRef != null && invoiceRef.equals(locked.getStripeInvoiceRef())) {
            paid(locked);
        }
    }

    /**
     * void と pending_update_expired の到着順には依存しない。
     * expiry や支払試行の失敗では、対象 invoice の void 帰属または現在状態の照合を待つ。
     */
    boolean failed(BillingContractChangeEntity change, String reason, String requestKey, String invoiceRef) {
        BillingContractOperationEntity original = lockOperation(change.getOperationId());
        entityManager.find(BillingContractEntity.class, change.getContractId(), LockModeType.PESSIMISTIC_WRITE);
        BillingContractChangeEntity locked = lockChange(change.getId());
        BillingContractOperationEntity operation = cancellation(locked.getId());
        if (operation == null) {
            return false;
        }
        if (invoiceRef != null && invoiceRef.equals(locked.getStripeInvoiceRef())) {
            if (PROVIDER_UNCOLLECTIBLE.equals(reason)) {
                finishLocked(original, locked, operation, Settlement.UNCOLLECTIBLE);
            } else if ("INVOICE_VOIDED".equals(reason) && !"UNKNOWN_REQUEST".equals(requestKey)) {
                boolean ownRequest = BillingContractOperationSagaService.stripeIdempotencyKeyOf(operation.getId())
                        .equals(requestKey);
                finishLocked(original, locked, operation, ownRequest ? Settlement.USER_VOID : Settlement.PROVIDER_VOID);
            }
        }
        return true;
    }

    /** recovery の古い観測が取消予約後の pointer を解放することを防ぐ。元 operation のロック下で呼ぶ。 */
    boolean hasCancellation(UUID changeId) {
        return cancellation(changeId) != null;
    }

    private BillingPlanChangeCancellationStatus finish(UUID operationId, Inspection inspection, Settlement settlement) {
        BillingContractOperationEntity initial = operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow();
        BillingContractChangeEntity change = changes.findByIdAndDeletedAtIsNull(initial.getTargetChangeId()).orElseThrow();
        BillingContractOperationEntity original = lockOperation(change.getOperationId());
        BillingContractEntity contract = entityManager.find(
                BillingContractEntity.class, change.getContractId(), LockModeType.PESSIMISTIC_WRITE);
        entityManager.refresh(contract);
        BillingContractChangeEntity locked = lockChange(change.getId());
        if (!inspection.invoiceRef().equals(locked.getStripeInvoiceRef())
                || !inspection.subscriptionRef().equals(locked.getStripeSubscriptionRef())
                || !inspection.subscriptionRef().equals(contract.getPspSubscriptionRef())
                || !inspection.customerRef().equals(contract.getPspCustomerRef())) {
            return null;
        }
        return finishLocked(original, locked, operations.findById(operationId).orElseThrow(), settlement);
    }

    private BillingPlanChangeCancellationStatus finishLocked(
                                  BillingContractOperationEntity original, BillingContractChangeEntity change,
                                  BillingContractOperationEntity operation, Settlement settlement) {
        if (BillingOperationTransitions.isTerminal(operation.getStatus())) {
            return null;
        }
        if (change.getStatus() == BillingContractChangeStatus.APPLIED
                || original.getStatus() == BillingOperationStatus.APPLIED) {
            paid(change);
            return null;
        }
        if (!PENDING.contains(change.getStatus()) || original.getStatus() != BillingOperationStatus.CALLING_STRIPE) {
            return null;
        }
        boolean ownRequest = settlement == Settlement.USER_VOID;
        String reason = settlement.reason;
        change.setStatus(ownRequest ? BillingContractChangeStatus.CANCELLED : BillingContractChangeStatus.FAILED);
        change.setVersion(change.getVersion() + 1);
        terminal(original, ownRequest ? BillingOperationStatus.CANCELLED : BillingOperationStatus.FAILED, reason);
        operation.setCancellationStatus(ownRequest
                ? BillingPlanChangeCancellationStatus.CANCELLED : BillingPlanChangeCancellationStatus.EXPIRED);
        terminal(operation, ownRequest ? BillingOperationStatus.APPLIED : BillingOperationStatus.FAILED, reason);
        pointers.hardDeleteByContractIdAndOperationId(change.getContractId(), original.getId());
        audit(AuditEventType.BILLING_PLAN_CHANGE_CANCEL_SETTLED, contracts.findById(change.getContractId()).orElseThrow(),
                change, operation, reason);
        return operation.getCancellationStatus();
    }

    private void observePaid(UUID operationId) {
        transaction.executeWithoutResult(tx -> {
            BillingContractOperationEntity operation = operations.findById(operationId).orElseThrow();
            BillingContractChangeEntity change = changes.findById(operation.getTargetChangeId()).orElseThrow();
            lockOperation(change.getOperationId());
            entityManager.refresh(operation);
            paid(lockChange(change.getId()));
        });
    }

    private void retryRequired(UUID operationId) {
        transaction.executeWithoutResult(tx -> {
            BillingContractOperationEntity initial = operations.findById(operationId).orElseThrow();
            BillingContractChangeEntity change = changes.findById(initial.getTargetChangeId()).orElseThrow();
            lockOperation(change.getOperationId());
            entityManager.refresh(initial);
            if (!BillingOperationTransitions.isTerminal(initial.getStatus())) {
                initial.setCancellationStatus(BillingPlanChangeCancellationStatus.RETRY_REQUIRED);
                initial.setUpdatedAt(clock.instant());
            }
        });
    }

    private BillingPlanChangeCancellationResponse response(UUID operationId) {
        BillingContractOperationEntity operation = operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow();
        return new BillingPlanChangeCancellationResponse(
                operation.getTargetChangeId(), operationId, operation.getCancellationStatus());
    }

    private BillingContractOperationEntity cancellation(UUID changeId) {
        return operations.findByTargetChangeIdAndKindAndDeletedAtIsNull(changeId, BillingOperationKind.PLAN_CHANGE_VOID)
                .orElse(null);
    }

    private BillingContractOperationEntity lockOperation(UUID operationId) {
        BillingContractOperationEntity operation = entityManager.find(
                BillingContractOperationEntity.class, operationId, LockModeType.PESSIMISTIC_WRITE);
        if (operation != null) {
            entityManager.refresh(operation);
        }
        return operation;
    }

    private BillingContractChangeEntity lockChange(UUID changeId) {
        BillingContractChangeEntity change = entityManager.find(
                BillingContractChangeEntity.class, changeId, LockModeType.PESSIMISTIC_WRITE);
        entityManager.refresh(change);
        return change;
    }

    private void terminal(BillingContractOperationEntity operation, BillingOperationStatus status, String reason) {
        BillingOperationTransitions.requireAllowed(operation.getStatus(), status);
        operation.setStatus(status);
        operation.setStep(BillingOperationTransitions.stepFor(operation.getKind(), status));
        operation.setErrorCode(reason);
        operation.setVersion(operation.getVersion() + 1);
        operation.setUpdatedAt(Instant.now(clock));
    }

    private void audit(AuditEventType event, BillingContractEntity contract, BillingContractChangeEntity change,
                       BillingContractOperationEntity operation, String reason) {
        String metadata = "{\"contractId\":\"" + contract.getId() + "\",\"changeId\":\"" + change.getId()
                + "\",\"operationId\":\"" + operation.getId() + "\",\"changeCreatedBy\":" + change.getCreatedBy()
                + ",\"cancellationRequestedBy\":" + operation.getCreatedBy()
                + ",\"settlementReason\":\"" + reason + "\"}";
        Long actorId = operation.getCreatedBy();
        Long teamId = contract.getScopeKind() == EntitlementScopeKind.TEAM ? contract.getScopeId() : null;
        Long organizationId = contract.getScopeKind() == EntitlementScopeKind.ORG ? contract.getScopeId() : null;
        // 非同期監査が確定前に書かれ、決着rollback後も成功記録だけが残ることを防ぐ。
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        auditLog.record(event.name(), actorId, null, teamId, organizationId,
                                null, null, null, metadata);
                    }
                });
    }

    private boolean matches(Inspection inspection, PlanChangeInvoiceSnapshot snapshot) {
        return snapshot != null && inspection.invoiceRef().equals(snapshot.invoiceRef())
                && inspection.subscriptionRef().equals(snapshot.subscriptionRef())
                && inspection.customerRef().equals(snapshot.customerRef())
                && inspection.customerRef().equals(snapshot.subscriptionCustomerRef())
                && inspection.invoiceRef().equals(snapshot.latestInvoiceRef());
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private record Inspection(String invoiceRef, String subscriptionRef, String customerRef, boolean finished) {}

    private enum Settlement {
        USER_VOID("USER_PLAN_CHANGE_VOID"),
        PROVIDER_VOID("PROVIDER_INVOICE_VOIDED"),
        UNCOLLECTIBLE(PROVIDER_UNCOLLECTIBLE);

        private final String reason;

        Settlement(String reason) {
            this.reason = reason;
        }
    }

    private record ProcessResult(BillingPlanChangeCancellationResponse response,
                                 BillingPlanChangeCancellationStatus settledStatus) {}
}
