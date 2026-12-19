package com.mannschaft.app.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingPlanApprovalAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 応答喪失後に Stripe の支払済み invoice を再照合し、既存の原子的確定へ合流する。 */
@Service
@RequiredArgsConstructor
public class BillingPlanPaidRecoveryService {
    private final BillingPlanApprovalAttemptRepository attempts;
    private final BillingCustomerJpaRepository customers;
    private final BillingContractOperationRepository operations;
    private final BillingContractRepository contracts;
    private final BillingContractChangeRepository changes;
    private final BillingChangePreviewRepository previews;
    private final BillingPriceBandVersionRepository bands;
    private final BillingAccessGuard access;
    private final BillingPlanChangeGateway gateway;
    private final BillingPlanChangeConfirmationService confirmation;
    private final EntityManager entityManager;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;

    /** 内部ではStripeを再読取し、根拠不一致時は検疫を保持する。新しいStripe書込みはしない。 */
    public boolean recover(PaymentApprovalActor actor, UUID contractId, UUID changeId) {
        var attempt = attempts.findByChangeId(changeId).orElse(null);
        var change = changes.findByIdAndDeletedAtIsNull(changeId).orElse(null);
        var contract = contracts.findByIdAndDeletedAtIsNull(contractId).orElse(null);
        if (attempt == null || change == null || contract == null || actor == null
                || !Objects.equals(attempt.getActorId(), actor.userId())
                || !Objects.equals(attempt.getContractId(), contractId)
                || !Objects.equals(change.getContractId(), contractId)
                || !access.canManageByActorId(actor.userId(), contract.getScopeKind(), contract.getScopeId())) return false;
        var operation = operations.findByIdAndDeletedAtIsNull(change.getOperationId()).orElse(null);
        var preview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
        var band = preview == null ? null : bands.findByIdAndDeletedAtIsNull(preview.getToPriceBandVersionId()).orElse(null);
        if (operation == null || preview == null || band == null || preview.getMemberCount() == null
                || operation.getKind() != BillingOperationKind.PLAN_CHANGE
                || !Objects.equals(preview.getActorId(), actor.userId())
                || !Objects.equals(preview.getBillingCustomerId(), attempt.getBillingCustomerId())
                || !Objects.equals(change.getBillingCustomerId(), attempt.getBillingCustomerId())
                || !Objects.equals(contract.getBillingCustomerId(), attempt.getBillingCustomerId())
                || !Objects.equals(contract.getPspCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(change.getToPriceBandVersionId(), preview.getToPriceBandVersionId())
                || customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(attempt.getBillingCustomerId(),
                    contract.getScopeKind(), contract.getScopeId(), "ACTIVE")
                    .filter(c -> Objects.equals(c.getPspCustomerRef(), attempt.getStripeCustomerRef())).isEmpty()) return false;
        if (operation.getStatus() == BillingOperationStatus.APPLIED && change.getStatus() == BillingContractChangeStatus.APPLIED) {
            return change.getStripeInvoiceRef() != null
                    && Objects.equals(contract.getPlanKey(), change.getToPlanKey())
                    && Objects.equals(contract.getPriceBandVersionId(), change.getToPriceBandVersionId());
        }
        if (operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED) return false;
        var observation = gateway.inspectPendingPlanChange(change.getStripeSubscriptionRef()).orElse(null);
        if (observation == null || observation.pending() || observation.amountDue() == null
                || !"paid".equals(observation.invoiceStatus()) || !"subscription_update".equals(observation.billingReason())
                || !("succeeded".equals(observation.paymentIntentStatus())
                    || (observation.amountDue() == 0 && observation.paymentIntentStatus() == null))
                || !Objects.equals(observation.operationRef(), operation.getId().toString())
                || !Objects.equals(observation.subscriptionRef(), change.getStripeSubscriptionRef())
                || !Objects.equals(observation.subscriptionRef(), contract.getPspSubscriptionRef())
                || !Objects.equals(observation.invoiceSubscriptionRef(), observation.subscriptionRef())
                || !Objects.equals(observation.subscriptionCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.invoiceCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.pendingPriceRef(), band.getStripePriceRef())
                || !Objects.equals(observation.pendingQuantity(), preview.getMemberCount().longValue())
                || observation.invoiceRef() == null || observation.invoiceRef().isBlank()) return false;
        try {
            var snapshot = mapper.readTree(preview.getAmountSnapshot());
            var amountNode = snapshot.get("stripeAmountDueNow");
            var currencyNode = snapshot.get("currency");
            var linesNode = snapshot.get("lines");
            if (amountNode == null || !amountNode.isIntegralNumber() || currencyNode == null || !currencyNode.isTextual()
                    || linesNode == null || !linesNode.isArray() || observation.currency() == null
                    || amountNode.longValue() != observation.amountDue()
                    || !currencyNode.textValue().equalsIgnoreCase(observation.currency())) return false;
            List<InvoicePreviewLine> lines = mapper.convertValue(linesNode, new TypeReference<>() { });
            if (!Objects.equals(lines, observation.invoiceLines())) return false;
        } catch (JsonProcessingException | IllegalArgumentException e) { return false; }
        Long observedChangeVersion = change.getVersion();
        String observedAmountSnapshot = preview.getAmountSnapshot();
        Boolean recovered = transaction.execute(tx -> {
            // Stripe I/O は TX の外。operation → contract → change をロックして同じ根拠を再照合する。
            var lockedOperation = entityManager.find(BillingContractOperationEntity.class, operation.getId(), LockModeType.PESSIMISTIC_WRITE);
            var lockedContract = entityManager.find(BillingContractEntity.class, contractId, LockModeType.PESSIMISTIC_WRITE);
            var lockedChange = entityManager.find(BillingContractChangeEntity.class, changeId, LockModeType.PESSIMISTIC_WRITE);
            if (lockedOperation == null || lockedContract == null || lockedChange == null) return false;
            entityManager.refresh(lockedOperation); entityManager.refresh(lockedContract); entityManager.refresh(lockedChange);
            var currentAttempt = attempts.findByChangeId(changeId).orElse(null);
            var currentPreview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
            var currentBand = currentPreview == null ? null : bands.findByIdAndDeletedAtIsNull(currentPreview.getToPriceBandVersionId()).orElse(null);
            if (currentAttempt == null || currentPreview == null || currentBand == null
                    || !Objects.equals(currentAttempt.getApprovalId(), attempt.getApprovalId())
                    || !Objects.equals(currentPreview.getAmountSnapshot(), observedAmountSnapshot)
                    || !Objects.equals(currentBand.getStripePriceRef(), observation.pendingPriceRef())
                    || !Objects.equals(lockedChange.getVersion(), observedChangeVersion)
                    || !Objects.equals(lockedChange.getOperationId(), operation.getId())
                    || !Objects.equals(lockedChange.getContractId(), contractId)
                    || !Objects.equals(lockedContract.getPspCustomerRef(), observation.invoiceCustomerRef())
                    || !Objects.equals(lockedContract.getPspSubscriptionRef(), observation.subscriptionRef())
                    || customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(attempt.getBillingCustomerId(),
                        lockedContract.getScopeKind(), lockedContract.getScopeId(), "ACTIVE")
                        .filter(c -> Objects.equals(c.getPspCustomerRef(), observation.invoiceCustomerRef())).isEmpty()
                    || !access.canManageByActorId(actor.userId(), lockedContract.getScopeKind(), lockedContract.getScopeId())
                    || lockedOperation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED
                    || (lockedChange.getStatus() != BillingContractChangeStatus.PENDING_PAYMENT
                        && lockedChange.getStatus() != BillingContractChangeStatus.REQUIRES_ACTION)
                    || (lockedChange.getStripeInvoiceRef() != null
                        && !Objects.equals(lockedChange.getStripeInvoiceRef(), observation.invoiceRef()))) return false;
            confirmation.confirmPaid(lockedChange, observation.invoiceRef());
            return true;
        });
        return Boolean.TRUE.equals(recovered);
    }
}
