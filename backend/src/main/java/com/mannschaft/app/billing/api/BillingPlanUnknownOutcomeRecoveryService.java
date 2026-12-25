package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.billing.BillingChangePreviewRepository;
import com.mannschaft.app.billing.BillingContractChangeEntity;
import com.mannschaft.app.billing.BillingContractChangeRepository;
import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractOperationEntity;
import com.mannschaft.app.billing.BillingContractOperationRepository;
import com.mannschaft.app.billing.BillingOperationKind;
import com.mannschaft.app.billing.BillingOperationStatus;
import com.mannschaft.app.billing.BillingPlanChangeGateway;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 応答喪失後、同じ Stripe operation の実物だけを読み取り 3DS 継続情報へ結び付ける。 */
@Service
@RequiredArgsConstructor
class BillingPlanUnknownOutcomeRecoveryService {
    private final BillingPlanApprovalService approval;
    private final BillingContractChangeRepository changes;
    private final BillingContractOperationRepository operations;
    private final BillingChangePreviewRepository previews;
    private final BillingPriceBandVersionRepository bands;
    private final BillingPlanChangeGateway gateway;
    private final EntityManager entityManager;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final Clock clock;

    /** 根拠が不足した場合は何も書かず、検疫と pointer を維持する。Stripe変更APIは呼ばない。 */
    enum RecoveryStatus { ACTION_REQUIRED, PAID, AWAITING_WEBHOOK, UNRESOLVED }
    RecoveryStatus recover(PaymentApprovalActor actor, UUID contractId, UUID changeId) {
        var attempt = approval.requireOwnedAttempt(actor, contractId, changeId, null, null);
        var change = changes.findByIdAndDeletedAtIsNull(changeId).orElse(null);
        if (change == null || !Objects.equals(change.getContractId(), contractId)) return RecoveryStatus.UNRESOLVED;
        var operation = operations.findByIdAndDeletedAtIsNull(change.getOperationId()).orElse(null);
        if (operation != null && operation.getStatus() == BillingOperationStatus.APPLIED
                && change.getStatus() == BillingContractChangeStatus.APPLIED) return RecoveryStatus.PAID;
        if (bindPaidEvidence(actor, contractId, changeId, attempt)) return RecoveryStatus.AWAITING_WEBHOOK;
        return inspect(actor, contractId, changeId, true) ? RecoveryStatus.ACTION_REQUIRED : RecoveryStatus.UNRESOLVED;
    }
    /** GET は確定済みの照合情報を検査するだけでDBを変更しない。 */
    boolean verifyCurrent(PaymentApprovalActor actor, UUID contractId, UUID changeId) {
        return inspect(actor, contractId, changeId, false);
    }
    /** paid証跡はinvoice参照だけを回収し、確定・pointer解放は署名付きwebhookへ委ねる。 */
    private boolean bindPaidEvidence(PaymentApprovalActor actor, UUID contractId, UUID changeId,
                                     BillingPlanApprovalAttemptEntity attempt) {
        var change = changes.findByIdAndDeletedAtIsNull(changeId).orElse(null);
        var operation = change == null ? null : operations.findByIdAndDeletedAtIsNull(change.getOperationId()).orElse(null);
        var preview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
        var band = preview == null ? null : bands.findByIdAndDeletedAtIsNull(preview.getToPriceBandVersionId()).orElse(null);
        if (change == null || operation == null || preview == null || preview.getMemberCount() == null || band == null
                || operation.getKind() != BillingOperationKind.PLAN_CHANGE
                || operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED
                || !Objects.equals(change.getCreatedBy(), actor.userId())
                || !Objects.equals(change.getBillingCustomerId(), attempt.getBillingCustomerId())
                || !Objects.equals(preview.getActorId(), actor.userId())
                || !Objects.equals(preview.getBillingCustomerId(), attempt.getBillingCustomerId())
                || !Objects.equals(change.getToPriceBandVersionId(), preview.getToPriceBandVersionId())) return false;
        BillingPlanChangePreviewService.AmountSnapshot expected;
        try { expected = mapper.readValue(preview.getAmountSnapshot(), BillingPlanChangePreviewService.AmountSnapshot.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { return false; }
        var observation = gateway.inspectPendingPlanChange(change.getStripeSubscriptionRef()).orElse(null);
        if (observation == null || observation.pending() || observation.amountDue() == null
                || !"paid".equals(observation.invoiceStatus()) || !"subscription_update".equals(observation.billingReason())
                || !("succeeded".equals(observation.paymentIntentStatus())
                    && Objects.equals(observation.intentAmount(), observation.amountDue())
                    && observation.intentCurrency() != null && observation.intentCurrency().equalsIgnoreCase(observation.currency())
                    || (observation.amountDue() == 0 && observation.paymentIntentStatus() == null))
                || !Objects.equals(observation.operationRef(), operation.getId().toString())
                || !Objects.equals(observation.subscriptionRef(), change.getStripeSubscriptionRef())
                || !Objects.equals(observation.invoiceSubscriptionRef(), observation.subscriptionRef())
                || !Objects.equals(observation.subscriptionCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.invoiceCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.pendingPriceRef(), band.getStripePriceRef())
                || !Objects.equals(observation.pendingQuantity(), preview.getMemberCount().longValue())
                || expected.currency() == null || observation.currency() == null
                || !expected.currency().equalsIgnoreCase(observation.currency())
                || expected.stripeAmountDueNow() != observation.amountDue()
                || expected.lines() == null || !expected.lines().equals(observation.invoiceLines())
                || observation.invoiceRef() == null || observation.invoiceRef().isBlank()) return false;
        Long observedVersion = change.getVersion();
        String observedSnapshot = preview.getAmountSnapshot();
        Boolean bound = transaction.execute(tx -> {
            var lockedOperation = entityManager.find(BillingContractOperationEntity.class, operation.getId(), LockModeType.PESSIMISTIC_WRITE);
            var lockedContract = entityManager.find(BillingContractEntity.class, contractId, LockModeType.PESSIMISTIC_WRITE);
            var lockedChange = entityManager.find(BillingContractChangeEntity.class, changeId, LockModeType.PESSIMISTIC_WRITE);
            if (lockedOperation == null || lockedContract == null || lockedChange == null) return false;
            entityManager.refresh(lockedOperation); entityManager.refresh(lockedContract); entityManager.refresh(lockedChange);
            approval.requireOwnedAttempt(actor, contractId, changeId, null, null);
            var currentPreview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
            var currentBand = currentPreview == null ? null : bands.findByIdAndDeletedAtIsNull(currentPreview.getToPriceBandVersionId()).orElse(null);
            if (currentPreview == null || currentBand == null
                    || !Objects.equals(currentPreview.getAmountSnapshot(), observedSnapshot)
                    || !Objects.equals(currentBand.getStripePriceRef(), observation.pendingPriceRef())
                    || !Objects.equals(lockedChange.getVersion(), observedVersion)
                    || lockedOperation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED
                    || !Objects.equals(lockedChange.getOperationId(), operation.getId())
                    || !Objects.equals(lockedChange.getContractId(), contractId)
                    || !Objects.equals(lockedContract.getPspSubscriptionRef(), observation.subscriptionRef())
                    || !Objects.equals(lockedContract.getPspCustomerRef(), observation.invoiceCustomerRef())
                    || (lockedChange.getStatus() != BillingContractChangeStatus.PENDING_PAYMENT
                        && lockedChange.getStatus() != BillingContractChangeStatus.REQUIRES_ACTION)
                    || (lockedChange.getStripeInvoiceRef() != null
                        && !Objects.equals(lockedChange.getStripeInvoiceRef(), observation.invoiceRef()))) return false;
            if (Objects.equals(lockedChange.getStripeInvoiceRef(), observation.invoiceRef())) return true;
            lockedChange.setStripeInvoiceRef(observation.invoiceRef());
            lockedChange.setVersion(lockedChange.getVersion() + 1L);
            changes.saveAndFlush(lockedChange);
            return true;
        });
        return Boolean.TRUE.equals(bound);
    }

    private boolean inspect(PaymentApprovalActor actor, UUID contractId, UUID changeId, boolean allowRepair) {
        var attempt = approval.requireOwnedAttempt(actor, contractId, changeId, null, null);
        var change = changes.findByIdAndDeletedAtIsNull(changeId).orElse(null);
        if (change == null || !Objects.equals(change.getContractId(), contractId)
                || !Objects.equals(change.getCreatedBy(), actor.userId())) return false;
        boolean missingOutcome = change.getStripeInvoiceRef() == null || change.getPendingUpdateExpiresAt() == null;
        var operation = operations.findByIdAndDeletedAtIsNull(change.getOperationId()).orElse(null);
        if (operation == null || operation.getKind() != BillingOperationKind.PLAN_CHANGE
                || (operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED
                    && operation.getStatus() != BillingOperationStatus.CALLING_STRIPE)
                || (missingOutcome && operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED)) return false;
        var preview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
        var band = preview == null ? null : bands.findByIdAndDeletedAtIsNull(preview.getToPriceBandVersionId()).orElse(null);
        if (preview == null || preview.getMemberCount() == null || band == null || band.getStripePriceRef() == null) return false;
        BillingPlanChangePreviewService.AmountSnapshot expected;
        try { expected = mapper.readValue(preview.getAmountSnapshot(), BillingPlanChangePreviewService.AmountSnapshot.class); }
        catch (JsonProcessingException | IllegalArgumentException e) { return false; }
        boolean dedicated = approval.authorize(actor.userId(), contractId).getInitialCardRegistrationId() != null;
        var observation = gateway.inspectPendingPlanChange(change.getStripeSubscriptionRef()).orElse(null);
        if (observation == null || !observation.pending() || observation.pendingExpiresAt() == null || observation.amountDue() == null
                || !Instant.ofEpochSecond(observation.pendingExpiresAt()).isAfter(clock.instant())
                || !Objects.equals(observation.operationRef(), operation.getId().toString())
                || !Objects.equals(observation.subscriptionRef(), change.getStripeSubscriptionRef())
                || !Objects.equals(observation.invoiceSubscriptionRef(), change.getStripeSubscriptionRef())
                || !Objects.equals(observation.subscriptionCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.invoiceCustomerRef(), attempt.getStripeCustomerRef())
                || !Objects.equals(observation.pendingPriceRef(), band.getStripePriceRef())
                || !Objects.equals(observation.pendingQuantity(), preview.getMemberCount().longValue())
                || !"subscription_update".equals(observation.billingReason()) || !"open".equals(observation.invoiceStatus())
                || (!"requires_action".equals(observation.paymentIntentStatus())
                    && !(dedicated && "requires_payment_method".equals(observation.paymentIntentStatus())))
                || !Objects.equals(observation.intentAmount(), observation.amountDue())
                || observation.intentCurrency() == null || observation.currency() == null
                || !observation.intentCurrency().equalsIgnoreCase(observation.currency())
                || expected.currency() == null || observation.currency() == null
                || !expected.currency().equalsIgnoreCase(observation.currency())
                || expected.stripeAmountDueNow() != observation.amountDue()
                || expected.lines() == null || !expected.lines().equals(observation.invoiceLines())
                || observation.invoiceRef() == null || observation.invoiceRef().isBlank()) return false;
        if (!missingOutcome) {
            return Objects.equals(change.getStripeInvoiceRef(), observation.invoiceRef())
                    && Objects.equals(change.getPendingUpdateExpiresAt(), Instant.ofEpochSecond(observation.pendingExpiresAt()));
        }
        if (!allowRepair) return false;
        String snapshot;
        try {
            snapshot = mapper.writeValueAsString(Map.of("items", List.of(Map.of("price", observation.pendingPriceRef(),
                    "quantity", observation.pendingQuantity())), "expiresAt", Instant.ofEpochSecond(observation.pendingExpiresAt()).toString()));
        } catch (JsonProcessingException e) { throw new IllegalStateException("保留変更を直列化できません", e); }
        Long observedChangeVersion = change.getVersion();
        String observedAmountSnapshot = preview.getAmountSnapshot();
        Boolean recovered = transaction.execute(tx -> {
            // 取消側と同じ順序で operation → contract → change をロックし、外部読取後の状態を再確認する。
            var lockedOperation = entityManager.find(BillingContractOperationEntity.class, operation.getId(), LockModeType.PESSIMISTIC_WRITE);
            var lockedContract = entityManager.find(BillingContractEntity.class, contractId, LockModeType.PESSIMISTIC_WRITE);
            var lockedChange = entityManager.find(BillingContractChangeEntity.class, changeId, LockModeType.PESSIMISTIC_WRITE);
            if (lockedOperation == null || lockedContract == null || lockedChange == null) return false;
            entityManager.refresh(lockedOperation); entityManager.refresh(lockedContract); entityManager.refresh(lockedChange);
            approval.requireOwnedAttempt(actor, contractId, changeId, null, null);
            var currentPreview = previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId).orElse(null);
            var currentBand = currentPreview == null ? null : bands.findByIdAndDeletedAtIsNull(currentPreview.getToPriceBandVersionId()).orElse(null);
            if (currentPreview == null || currentBand == null
                    || !Objects.equals(currentPreview.getAmountSnapshot(), observedAmountSnapshot)
                    || !Objects.equals(currentBand.getStripePriceRef(), observation.pendingPriceRef())
                    || !Objects.equals(lockedChange.getVersion(), observedChangeVersion)
                    || lockedOperation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED
                    || !Objects.equals(lockedOperation.getId(), lockedChange.getOperationId())
                    || !Objects.equals(lockedChange.getContractId(), contractId)
                    || !Objects.equals(lockedChange.getStripeSubscriptionRef(), observation.subscriptionRef())
                    || !Objects.equals(lockedContract.getPspCustomerRef(), observation.invoiceCustomerRef())
                    || (lockedChange.getStatus() != BillingContractChangeStatus.PENDING_PAYMENT
                        && lockedChange.getStatus() != BillingContractChangeStatus.REQUIRES_ACTION)
                    || (lockedChange.getStripeInvoiceRef() != null
                        && !Objects.equals(lockedChange.getStripeInvoiceRef(), observation.invoiceRef()))
                    || !Instant.ofEpochSecond(observation.pendingExpiresAt()).isAfter(clock.instant())) return false;
            lockedChange.setStripeInvoiceRef(observation.invoiceRef());
            lockedChange.setStatus(BillingContractChangeStatus.REQUIRES_ACTION);
            lockedChange.setPendingUpdateExpiresAt(Instant.ofEpochSecond(observation.pendingExpiresAt()));
            lockedChange.setPendingUpdateTargetSnapshot(snapshot);
            lockedChange.setExpiresAt(Instant.ofEpochSecond(observation.pendingExpiresAt()));
            lockedChange.setVersion(lockedChange.getVersion() + 1L);
            changes.saveAndFlush(lockedChange);
            return true;
        });
        return Boolean.TRUE.equals(recovered);
    }
}
