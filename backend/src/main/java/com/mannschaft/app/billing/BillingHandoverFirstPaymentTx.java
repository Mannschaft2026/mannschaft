package com.mannschaft.app.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingHandoverFirstPaymentAttempt.Outcome;
import com.mannschaft.app.billing.BillingPayerHandoverActorOperations.LockedActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.ApprovedCharge;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.Quote;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.Settlement;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
class BillingHandoverFirstPaymentTx {

    private final BillingPayerHandoverRequestRepository handovers;
    private final BillingContractRepository contracts;
    private final BillingPriceBandVersionRepository prices;
    private final BillingHandoverFirstPaymentAttemptRepository attempts;
    private final BillingOperationAuthorizer authorizer;
    private final BillingHandoverCardEvidence cards;
    private final PaymentApprovalService approvals;
    private final BillingContractCancelService cancels;
    private final BillingPayerHandoverFirstPaymentGrants grants;
    private final BillingPayerHandoverSlotReservation slots;
    private final ActiveContractPointerRepository pointers;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    record Terms(UUID oldContractId, Long oldContractVersion, String productName, Quote quote,
                 String cardBrand, String cardLast4) { }

    record Dispatch(Long payerUserId, ApprovedCharge charge, Instant firstSubmittedAt,
                    boolean canSubmit, boolean cancelConfirmed) { }

    record State(UUID handoverRequestId, UUID newContractId, PayerHandoverStatus status,
                 String paymentPhase, Instant graceExpiresAt) { }

    record Context(UUID contractId, Long version, String subscriptionId, String monthlyPriceId,
                   long amount, Instant periodEnd, String name, BillingHandoverFirstPaymentAttempt attempt) { }

    private BillingPayerHandoverRequestEntity requireHandover(UUID id) {
        return handovers.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
    }

    private BillingContractEntity requireContract(UUID id) {
        return contracts.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND));
    }

    private void requireActor(BillingPayerHandoverRequestEntity handover, EntitlementScopeKind kind, Long scopeId,
                              LockedActor locked) {
        if (kind != handover.getScopeKind() || !Objects.equals(scopeId, handover.getScopeId())) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_FOUND);
        }
        authorizer.requireCanManageForLockedActor(locked, kind, scopeId);
        authorizer.requireCurrentHandoverAdmin(locked, kind, scopeId, handover.getOldPayerUserId());
        if (handover.getNewPayerUserId() != null && !Objects.equals(locked.id(), handover.getNewPayerUserId())) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ACCEPTABLE);
        }
    }

    State state(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor actor) {
        var handover = requireHandover(id);
        requireActor(handover, kind, scopeId, actor);
        return state(handover);
    }

    Context context(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor actor) {
        var handover = requireHandover(id);
        requireActor(handover, kind, scopeId, actor);
        var old = requireContract(handover.getOldContractId());
        var active = activeAttempt(handover);
        requireEligible(handover, old, active);
        var priceId = prices.findByIdAndDeletedAtIsNull(old.getPriceBandVersionId())
                .filter(price -> "JPY".equalsIgnoreCase(price.getCurrency()))
                .map(BillingPriceBandVersionEntity::getStripePriceRef)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE));
        return new Context(old.getId(), old.getVersion(), old.getPspSubscriptionRef(), priceId,
                old.getPriceJpySnapshot(), periodEnd(old), displayName(old), active);
    }

    private void requireEligible(BillingPayerHandoverRequestEntity handover, BillingContractEntity old,
                                 BillingHandoverFirstPaymentAttempt active) {
        var now = clock.instant();
        if (active != null) {
            if (handover.getStatus() == PayerHandoverStatus.SWITCHING
                    && active.getOutcome() == Outcome.DECLINED && now.isBefore(active.deadline())) {
                return;
            }
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ACCEPTABLE);
        }
        if ((handover.getStatus() != PayerHandoverStatus.REQUESTED
                && handover.getStatus() != PayerHandoverStatus.REQUIRES_PAYMENT_METHOD)
                || !handover.getExpiresAt().isAfter(now) || old.getStatus() != ContractStatus.ACTIVE
                || old.getBillingCustomerId() == null || old.getPriceBandVersionId() == null
                || old.getPspSubscriptionRef() == null || old.getPriceJpySnapshot() == null
                || old.getPriceJpySnapshot() <= 0 || old.getCurrentPeriodEnd() == null
                || !periodEnd(old).isAfter(now.plus(BillingPayerHandoverService.PERIOD_END_SAFETY_MARGIN))) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
    }

    State reserve(EntitlementScopeKind kind, Long scopeId, UUID id, LockedActor locked, PaymentApprovalActor actor,
                  UUID approvalId, PaymentApprovalStore.Binding binding, Terms terms) {
        var handover = requireHandover(id);
        requireActor(handover, kind, scopeId, locked);
        var active = activeAttempt(handover);
        if (active != null && approvalId.equals(active.getApprovalId())) {
            approvals.requireConsumed(approvalId, binding);
            return state(handover);
        }
        var old = requireContract(handover.getOldContractId());
        requireEligible(handover, old, active);
        var quote = terms.quote().request();
        if (!Objects.equals(old.getId(), terms.oldContractId())
                || !Objects.equals(old.getVersion(), terms.oldContractVersion())
                || !Objects.equals(old.getPspSubscriptionRef(), quote.oldSubscriptionId())
                || !Objects.equals(periodEnd(old), quote.oldPeriodEnd())
                || old.getPriceJpySnapshot() != quote.monthlyAmountJpy()
                || !displayName(old).equals(terms.productName())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var card = (active == null
                ? cards.findConfirmed(id, actor)
                : cards.findAccepted(id, actor.userId(), quote.registrationId(), quote.customerId(),
                        quote.paymentMethodId())).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (!Objects.equals(card.registrationId(), quote.registrationId())
                || !Objects.equals(card.customerId(), quote.customerId())
                || !Objects.equals(card.paymentMethodId(), quote.paymentMethodId())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }

        var now = clock.instant();
        approvals.consumeForRetry(approvalId, binding);
        UUID successorId = handover.getNewContractId();
        if (active == null) {
            var successor = contracts.save(BillingContractEntity.builder()
                    .scopeKind(kind).scopeId(scopeId).organizationId(old.getOrganizationId())
                    .contractKind(old.getContractKind()).planKey(old.getPlanKey()).featureKey(old.getFeatureKey())
                    .priceBandVersionId(old.getPriceBandVersionId()).priceJpySnapshot(old.getPriceJpySnapshot())
                    .memberCountSnapshot(old.getMemberCountSnapshot()).bandNoSnapshot(old.getBandNoSnapshot())
                    .billingCustomerId(old.getBillingCustomerId()).pspCustomerRef(quote.customerId())
                    .initialCardRegistrationId(quote.registrationId())
                    .contractedAt(LocalDateTime.ofInstant(now, clock.getZone())).createdBy(actor.userId())
                    .status(ContractStatus.PENDING_HANDOVER).payerUserId(actor.userId()).handoverRequestId(id)
                    .build());
            successorId = successor.getId();
            handover.setNewContractId(successorId);
            handover.setNewPayerUserId(actor.userId());
            handover.setAcceptedAt(now);
            handover.setStatus(PayerHandoverStatus.ACCEPTED);
            // Stripeの予約応答を取りこぼしても、旧契約の期末から限られた利用権を維持できるように準備する。
            grants.prepareGrace(old, successor, quote.oldPeriodEnd());
        }
        var command = new ApprovedCharge(approvalId, id, successorId, terms.quote());
        attempts.save(new BillingHandoverFirstPaymentAttempt(approvalId, id, serialize(command),
                now, quote.oldPeriodEnd(), quote.nextPeriodStart()));
        handover.setFirstPaymentApprovalId(approvalId);
        return state(handover);
    }

    Dispatch dispatch(UUID id, LockedActor actor) {
        var handover = requireHandover(id);
        if (!Objects.equals(handover.getNewPayerUserId(), actor.id())) {
            return null;
        }
        requireActor(handover, handover.getScopeKind(), handover.getScopeId(), actor);
        var attempt = activeAttempt(handover);
        if (attempt == null || attempt.getOutcome() != Outcome.AWAITING_PAYMENT) {
            return null;
        }
        var command = charge(attempt);
        boolean confirmed = handover.getOldCancelScheduledAt() != null;
        boolean canSubmit = confirmed && clock.instant().isBefore(attempt.deadline());
        return new Dispatch(actor.id(), command, attempt.getFirstSubmittedAt(), canSubmit, confirmed);
    }

    Instant reserveFirstCharge(UUID id, UUID approvalId) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || handover.getStatus() != PayerHandoverStatus.SWITCHING
                || handover.getOldCancelScheduledAt() == null || !attempt.reserveSubmission(clock.instant())) {
            return null;
        }
        return attempt.getFirstSubmittedAt();
    }

    Dispatch readDispatch(UUID id) {
        var handover = requireHandover(id);
        var attempt = activeAttempt(handover);
        if (attempt == null || attempt.getOutcome() == Outcome.PAID || attempt.getOutcome() == Outcome.EXPIRED
                || handover.getStatus() == PayerHandoverStatus.EXPIRED) {
            return null;
        }
        return new Dispatch(handover.getNewPayerUserId(), charge(attempt), attempt.getFirstSubmittedAt(),
                false, handover.getOldCancelScheduledAt() != null);
    }

    boolean expireDeclined(UUID id, UUID approvalId) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || attempt.getOutcome() != Outcome.DECLINED) {
            return false;
        }
        if (!clock.instant().isBefore(attempt.deadline())) {
            expire(id, approvalId);
        }
        return true;
    }

    boolean reserveOldCancellation(UUID id, UUID approvalId) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || handover.getOldCancelScheduledAt() != null
                || attempt.getOutcome() != Outcome.AWAITING_PAYMENT
                || !clock.instant().isBefore(attempt.getOldPeriodEnd())) {
            return false;
        }
        var old = requireContract(handover.getOldContractId());
        if (old.getStatus() != ContractStatus.ACTIVE || !Objects.equals(periodEnd(old), attempt.getOldPeriodEnd())) {
            return false;
        }
        if (attempt.getOldCancelSubmittedAt() == null) {
            attempt.recordOldCancellationSubmission(clock.instant());
        }
        return true;
    }

    void confirmOldCancellation(UUID id, UUID approvalId, Instant observedPeriodEnd, boolean verifiedEnded) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || handover.getOldCancelScheduledAt() != null
                || !attempt.getOldPeriodEnd().equals(observedPeriodEnd)) {
            return;
        }
        var old = requireContract(handover.getOldContractId());
        var successor = requireContract(handover.getNewContractId());
        if (!Objects.equals(periodEnd(old), observedPeriodEnd)
                || successor.getStatus() != ContractStatus.PENDING_HANDOVER) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        if (verifiedEnded) {
            slots.recoverAfterVerifiedEnd(old, successor);
        } else {
            slots.reserve(old, successor);
        }
        if (old.getStatus() == ContractStatus.ACTIVE) {
            cancels.applyRecoveredCancel(old.getId(), old.getCurrentPeriodEnd());
        }
        if (verifiedEnded) {
            grants.grantOnDecline(old, successor, observedPeriodEnd);
        } else {
            grants.prepareGrace(old, successor, observedPeriodEnd);
        }
        handover.setOldCancelScheduledAt(clock.instant());
        handover.setStatus(PayerHandoverStatus.SWITCHING);
    }

    void markDefiniteDecline(UUID id, UUID approvalId) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || attempt.getOutcome() != Outcome.AWAITING_PAYMENT) {
            return;
        }
        var now = clock.instant();
        attempt.applyDefiniteOutcome(Outcome.DECLINED, now);
        if (handover.getFirstPaymentDeclinedAt() == null) {
            handover.setFirstPaymentDeclinedAt(now);
            events.publishEvent(new BillingPayerHandoverNotificationEvent(
                    BillingPayerHandoverNotificationKind.FIRST_PAYMENT_DECLINED, id, handover.getScopeKind(),
                    handover.getScopeId(), List.of(handover.getNewPayerUserId()), null));
        }
    }

    void settle(UUID id, UUID approvalId, Settlement settlement) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || attempt.getOutcome() != Outcome.AWAITING_PAYMENT) {
            return;
        }
        var now = clock.instant();
        var old = requireContract(handover.getOldContractId());
        var successor = requireContract(handover.getNewContractId());
        grants.grantOnSettlement(old, successor, attempt.getOldPeriodEnd(),
                attempt.getFirstSubmittedAt(), settlement.paidAt());
        attempt.recordPaid(settlement.stripeInvoiceId());
        successor.setPspSubscriptionRef(settlement.stripeSubscriptionId());
        successor.setCurrentPeriodEnd(LocalDateTime.ofInstant(attempt.getNextPeriodStart(), clock.getZone()));
        successor.setStatus(ContractStatus.ACTIVE);
        old.setStatus(ContractStatus.CANCELLED);
        old.setCancelledAt(LocalDateTime.ofInstant(attempt.getOldPeriodEnd(), clock.getZone()));
        handover.setPspNewSubscriptionRef(settlement.stripeSubscriptionId());
        handover.setCompletedAt(now);
        handover.setStatus(PayerHandoverStatus.COMPLETED);
    }

    void expire(UUID id, UUID approvalId) {
        var handover = requireHandover(id);
        var attempt = matchingAttempt(handover, approvalId);
        if (attempt == null || clock.instant().isBefore(attempt.deadline()) || attempt.getOutcome() == Outcome.PAID
                || attempt.getOutcome() == Outcome.EXPIRED) {
            return;
        }
        if (attempt.getOutcome() == Outcome.AWAITING_PAYMENT) {
            attempt.applyDefiniteOutcome(Outcome.EXPIRED, clock.instant());
        }
        var successor = requireContract(handover.getNewContractId());
        String feature = successor.getContractKind() == ContractKind.ADDON ? successor.getFeatureKey() : "";
        pointers.hardDeleteBySlotAndContractId(successor.getScopeKind(), successor.getScopeId(),
                successor.getContractKind(), feature, successor.getId());
        successor.setStatus(ContractStatus.EXPIRED);
        handover.setStatus(PayerHandoverStatus.EXPIRED);
    }

    private State state(BillingPayerHandoverRequestEntity handover) {
        var attempt = activeAttempt(handover);
        String phase = switch (handover.getStatus()) {
            case COMPLETED -> "PAID";
            case EXPIRED, FAILED -> "EXPIRED";
            default -> {
                if (attempt == null) yield "READY";
                if (attempt.getOutcome() == Outcome.DECLINED) {
                    yield clock.instant().isBefore(attempt.deadline()) ? "REAPPROVAL_REQUIRED" : "EXPIRED";
                }
                yield handover.getOldCancelScheduledAt() != null && clock.instant().isBefore(attempt.getOldPeriodEnd())
                        ? "SCHEDULED" : "COLLECTING";
            }
        };
        return new State(handover.getId(), handover.getNewContractId(), handover.getStatus(),
                phase, attempt == null ? null : attempt.deadline());
    }

    private BillingHandoverFirstPaymentAttempt activeAttempt(BillingPayerHandoverRequestEntity handover) {
        var id = handover.getFirstPaymentApprovalId();
        return id == null ? null : attempts.findByApprovalId(id).orElseThrow();
    }

    private BillingHandoverFirstPaymentAttempt matchingAttempt(BillingPayerHandoverRequestEntity handover, UUID id) {
        return Objects.equals(handover.getFirstPaymentApprovalId(), id) ? activeAttempt(handover) : null;
    }

    ApprovedCharge charge(BillingHandoverFirstPaymentAttempt attempt) {
        try {
            return mapper.readValue(attempt.getApprovedTerms(), ApprovedCharge.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("確定済みの初回請求条件を読み取れません", e);
        }
    }

    private String serialize(ApprovedCharge command) {
        try {
            return mapper.writeValueAsString(command);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("初回請求条件を記録できません", e);
        }
    }

    private Instant periodEnd(BillingContractEntity contract) {
        return contract.getCurrentPeriodEnd() == null ? null
                : contract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant();
    }

    private String displayName(BillingContractEntity contract) {
        return contract.getContractKind() == ContractKind.ADDON ? contract.getFeatureKey() : contract.getPlanKey();
    }
}
