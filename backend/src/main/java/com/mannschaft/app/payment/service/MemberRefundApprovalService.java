package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.escrow.EscrowRefundAttempt;
import com.mannschaft.app.payment.escrow.EscrowRefundAttemptRepository;
import com.mannschaft.app.payment.escrow.EscrowTransactionRepository;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.entity.MemberRefundReauthorizationEntity;
import com.mannschaft.app.payment.repository.MemberRefundReauthorizationRepository;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

/** 会費返金の正本を照合し、Stripe 呼出し前に承認済み試行を永続化する。 */
@Service
@RequiredArgsConstructor
public class MemberRefundApprovalService {
    private final ScopeContentAccessGate access;
    private final PaymentItemService items;
    private final MemberPaymentRepository payments;
    private final MemberRefundAttemptRepository attempts;
    private final MemberRefundReauthorizationRepository reauthorizations;
    private final EscrowTransactionRepository escrows;
    private final EscrowRefundAttemptRepository escrowRefundAttempts;
    private final StripePaymentProvider stripe;
    private final PaymentApprovalService approvals;
    private final MemberRefundQuoteStore quotes;
    private final NameResolverService names;
    private final SecretTokenVault vault = new SecretTokenVault();

    public enum Scope { TEAM, ORGANIZATION }
    public record Prepared(UUID transactionId, Long paymentId, String itemName, String recipientName,
                           String scopeName, long amountMinor, String currency, String feeBearer) { }
    public record Reservation(UUID attemptId, String chargeId, long amountMinor, String refundId,
                              MemberRefundAttemptEntity.Status status) { }
    private record Snapshot(MemberPaymentEntity payment, PaymentItemEntity item,
                            StripePaymentProvider.RefundableCharge charge) { }

    /** 見積の取得だけを行い、返金実行時に同じ条件を行ロック下で再照合する。 */
    public Prepared prepare(Scope scope, Long scopeId, Long itemId, Long paymentId, PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var item = authorize(scope, scopeId, itemId, actor);
        var payment = payments.findOneByIdAndPaymentItemId(paymentId, itemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
        var snapshot = snapshot(payment, item);
        var binding = binding(scope, scopeId, actor, snapshot);
        UUID approval = approvals.prepare(binding);
        quotes.save(approval, actor, paymentId, snapshot.charge(), vault.hash(binding.toString()));
        Long recipientId = payment.getPayerUserId() == null ? payment.getUserId() : payment.getPayerUserId();
        return new Prepared(approval, paymentId, item.getName(), names.resolveUserDisplayName(recipientId),
                names.resolveScopeName(scope.name(), scopeId), snapshot.charge().remainingMinor(),
                snapshot.charge().currency(), "PLATFORM");
    }

    public PaymentApprovalStore.Binding currentBinding(Scope scope, Long scopeId, Long itemId, Long paymentId,
                                                       UUID approvalId, PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var draft = quotes.require(approvalId, actor, paymentId);
        if (draft.recoveryAttemptId() != null) {
            var recovery = recovery(scope, scopeId, itemId, paymentId, draft.recoveryAttemptId(), actor, false);
            var binding = recoveryBinding(scope, scopeId, actor, recovery.snapshot(), recovery.attempt());
            if (!draft.bindingHash().equals(vault.hash(binding.toString()))) throw required();
            return binding;
        }
        var item = authorize(scope, scopeId, itemId, actor);
        var payment = payments.findOneByIdAndPaymentItemId(paymentId, itemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
        var binding = binding(scope, scopeId, actor, snapshotFromDraft(payment, item, draft.charge()));
        if (!draft.bindingHash().equals(vault.hash(binding.toString()))) throw required();
        return binding;
    }

    /** 取引・認可・Stripe 残額を行ロック下で再評価し、Stripe の書込み前に commit する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Reservation reserve(Scope scope, Long scopeId, Long itemId, Long paymentId, UUID approvalId,
                               PaymentApprovalActor actor) {
        var draft = quotes.require(approvalId, actor, paymentId);
        if (draft.recoveryAttemptId() != null) throw required();
        var item = authorize(scope, scopeId, itemId, actor);
        var payment = lockPaymentAndEscrow(paymentId, itemId);
        var existing = attempts.findByApprovalId(approvalId);
        if (existing.isPresent()) {
            var attempt = existing.get();
            if (!attempt.getBindingHash().equals(draft.bindingHash())) throw required();
            requireExisting(scope, scopeId, itemId, paymentId, actor, item, payment, attempt);
            return result(attempt);
        }
        if (!attempts.findCurrentForUpdate(paymentId, MemberRefundAttemptEntity.Status.FAILED).isEmpty()) {
            throw required();
        }
        var snapshot = snapshotFromDraft(payment, item, draft.charge());
        var binding = binding(scope, scopeId, actor, snapshot);
        if (!draft.bindingHash().equals(vault.hash(binding.toString()))) throw required();
        approvals.consume(approvalId, binding);
        var charge = snapshot.charge();
        var attempt = attempts.saveAndFlush(MemberRefundAttemptEntity.builder().approvalId(approvalId)
                .memberPaymentId(paymentId).paymentItemId(itemId).actorUserId(actor.userId())
                .sessionHash(actor.sessionHash()).bindingHash(vault.hash(binding.toString()))
                .stripePaymentIntentId(charge.paymentIntentId()).stripeChargeId(charge.chargeId())
                .stripeTransferId(charge.transferId())
                .amountMinor(charge.remainingMinor()).capturedMinor(charge.capturedMinor())
                .refundedMinor(charge.refundedMinor()).currency(charge.currency())
                .status(MemberRefundAttemptEntity.Status.RESERVED).build());
        return result(attempt);
    }

    /** 送信時にも既存試行と権限を再評価し、同じ返金行をロックする。 */
    @Transactional(propagation = Propagation.MANDATORY)
    MemberRefundAttemptEntity lockApprovedAttempt(Scope scope, Long scopeId, Long itemId, Long paymentId,
                                                   UUID approvalId, PaymentApprovalActor actor) {
        var item = authorize(scope, scopeId, itemId, actor);
        var payment = lockPaymentAndEscrow(paymentId, itemId);
        if (approvalId == null) throw required();
        var attempt = attempts.findByApprovalId(approvalId).orElseThrow(this::required);
        requireExisting(scope, scopeId, itemId, paymentId, actor, item, payment, attempt);
        return attempt;
    }

    private void requireExisting(Scope scope, Long scopeId, Long itemId, Long paymentId, PaymentApprovalActor actor,
                                 PaymentItemEntity item, MemberPaymentEntity payment, MemberRefundAttemptEntity attempt) {
        if (!attempt.getMemberPaymentId().equals(paymentId) || !attempt.getPaymentItemId().equals(itemId)
                || !attempt.getActorUserId().equals(actor.userId())
                || !attempt.getSessionHash().equals(actor.sessionHash())
                || !Objects.equals(payment.getStripePaymentIntentId(), attempt.getStripePaymentIntentId())
                || payment.getPaymentMethod() != PaymentMethod.STRIPE
                || payment.getCurrency() == null || !payment.getCurrency().equalsIgnoreCase(attempt.getCurrency())
                || (attempt.getStatus() == MemberRefundAttemptEntity.Status.RESERVED && payment.getStatus() != PaymentStatus.PAID)
                || (attempt.getStatus() == MemberRefundAttemptEntity.Status.SENDING
                    && payment.getStatus() != PaymentStatus.PAID && payment.getStatus() != PaymentStatus.REFUNDED)
                || attempt.getStatus() == MemberRefundAttemptEntity.Status.FAILED) throw required();
        var historical = new StripePaymentProvider.RefundableCharge(attempt.getStripePaymentIntentId(),
                attempt.getStripeChargeId(), attempt.getCapturedMinor(), attempt.getRefundedMinor(),
                attempt.getCurrency(), attempt.getStripeTransferId());
        var binding = binding(scope, scopeId, actor, new Snapshot(payment, item, historical));
        if (!attempt.getBindingHash().equals(vault.hash(binding.toString()))) throw required();
        approvals.requireConsumed(attempt.getApprovalId(), binding);
    }

    private record Recovery(MemberRefundAttemptEntity attempt, Snapshot snapshot,
                            StripePaymentProvider.ExplicitRefundDetails refund) { }

    /** 元の実行者が現在も管理権限を持つ場合だけ、既存 Stripe 返金の再認証を準備する。 */
    public Prepared prepareRecovery(Scope scope, Long scopeId, Long itemId, Long paymentId,
                                    UUID attemptId, PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var recovery = recovery(scope, scopeId, itemId, paymentId, attemptId, actor, false);
        var binding = recoveryBinding(scope, scopeId, actor, recovery.snapshot(), recovery.attempt());
        UUID approvalId = approvals.prepare(binding);
        quotes.saveRecovery(approvalId, actor, paymentId, recovery.snapshot().charge(), vault.hash(binding.toString()), recovery.attempt().getId());
        var p = recovery.snapshot().payment();
        Long recipient = p.getPayerUserId() == null ? p.getUserId() : p.getPayerUserId();
        return new Prepared(approvalId, paymentId, recovery.snapshot().item().getName(), names.resolveUserDisplayName(recipient),
                names.resolveScopeName(scope.name(), scopeId), recovery.attempt().getAmountMinor(),
                recovery.attempt().getCurrency(), "PLATFORM");
    }

    /** 新しい承認を元試行へ追記し、存在が確認できた同じ Refund のみを反映する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Reservation recover(Scope scope, Long scopeId, Long itemId, Long paymentId,
                               UUID approvalId, PaymentApprovalActor actor) {
        var draft = quotes.require(approvalId, actor, paymentId);
        if (draft.recoveryAttemptId() == null) throw required();
        var recovery = recovery(scope, scopeId, itemId, paymentId, draft.recoveryAttemptId(), actor, true);
        var binding = recoveryBinding(scope, scopeId, actor, recovery.snapshot(), recovery.attempt());
        String hash = vault.hash(binding.toString());
        if (!draft.bindingHash().equals(hash)) throw required();
        var prior = reauthorizations.findByApprovalId(approvalId);
        if (prior.isPresent()) {
            var r = prior.get();
            if (!r.getMemberRefundAttemptId().equals(recovery.attempt().getId())
                    || !r.getActorUserId().equals(actor.userId()) || !r.getSessionHash().equals(actor.sessionHash())
                    || !r.getBindingHash().equals(hash)) throw required();
            approvals.requireConsumed(approvalId, binding);
        } else {
            approvals.consume(approvalId, binding);
            reauthorizations.saveAndFlush(MemberRefundReauthorizationEntity.builder()
                    .memberRefundAttemptId(recovery.attempt().getId()).approvalId(approvalId)
                    .actorUserId(actor.userId()).sessionHash(actor.sessionHash()).bindingHash(hash).build());
        }
        var attempt = recovery.attempt();
        var refund = recovery.refund();
        if (attempt.getStatus() == MemberRefundAttemptEntity.Status.SENDING) attempt.recordSubmitted(refund.refundId());
        if ("succeeded".equals(refund.status()) && attempt.getStatus() == MemberRefundAttemptEntity.Status.SUBMITTED) {
            var payment = recovery.snapshot().payment();
            if (payment.getStatus() == PaymentStatus.PAID) payment.markAsRefunded(refund.refundId());
            else if (payment.getStatus() != PaymentStatus.REFUNDED
                    || !Objects.equals(payment.getStripeRefundId(), refund.refundId())) throw required();
            attempt.markSucceeded();
        }
        return result(attempt);
    }

    private Recovery recovery(Scope scope, Long scopeId, Long itemId, Long paymentId, UUID attemptId,
                              PaymentApprovalActor actor, boolean lock) {
        var item = authorize(scope, scopeId, itemId, actor);
        var payment = lock ? lockPaymentAndEscrow(paymentId, itemId) : readPaymentAndEscrow(paymentId, itemId);
        var candidates = lock ? attempts.findCurrentForUpdate(paymentId, MemberRefundAttemptEntity.Status.FAILED)
                : attempts.findByMemberPaymentIdAndStatusNot(paymentId, MemberRefundAttemptEntity.Status.FAILED);
        if (candidates.size() != 1) throw required();
        var attempt = candidates.get(0);
        if (attemptId != null && !attempt.getId().equals(attemptId)) throw required();
        if (!attempt.getActorUserId().equals(actor.userId()) || !attempt.getPaymentItemId().equals(itemId)
                || !attempt.getMemberPaymentId().equals(paymentId) || payment.getPaymentMethod() != PaymentMethod.STRIPE
                || !Objects.equals(payment.getStripePaymentIntentId(), attempt.getStripePaymentIntentId())
                || payment.getCurrency() == null || !payment.getCurrency().equalsIgnoreCase(attempt.getCurrency())
                || (payment.getStatus() != PaymentStatus.PAID && payment.getStatus() != PaymentStatus.REFUNDED)
                || (attempt.getStatus() != MemberRefundAttemptEntity.Status.SENDING
                    && attempt.getStatus() != MemberRefundAttemptEntity.Status.SUBMITTED
                    && attempt.getStatus() != MemberRefundAttemptEntity.Status.SUCCEEDED)) throw required();
        var historical = new StripePaymentProvider.RefundableCharge(attempt.getStripePaymentIntentId(), attempt.getStripeChargeId(),
                attempt.getCapturedMinor(), attempt.getRefundedMinor(), attempt.getCurrency(), attempt.getStripeTransferId());
        var snapshot = new Snapshot(payment, item, historical);
        var originalActor = new PaymentApprovalActor(attempt.getActorUserId(), attempt.getSessionHash());
        if (!attempt.getBindingHash().equals(vault.hash(binding(scope, scopeId, originalActor, snapshot).toString()))) throw required();
        var charge = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        if (!attempt.getStripePaymentIntentId().equals(charge.paymentIntentId())
                || !attempt.getStripeChargeId().equals(charge.chargeId())
                || attempt.getCapturedMinor() != charge.capturedMinor()
                || charge.refundedMinor() < attempt.getRefundedMinor()
                || charge.refundedMinor() > attempt.getCapturedMinor()
                || !attempt.getCurrency().equalsIgnoreCase(charge.currency())
                || !Objects.equals(attempt.getStripeTransferId(), charge.transferId())) throw required();
        var refund = stripe.findExplicitRefund(attempt.getStripePaymentIntentId(), "member-refund-" + attempt.getId())
                .orElseThrow(this::required);
        if (!attempt.getStripePaymentIntentId().equals(refund.paymentIntentId())
                || !attempt.getStripeChargeId().equals(refund.chargeId()) || attempt.getAmountMinor() != refund.amountMinor()
                || !attempt.getCurrency().equalsIgnoreCase(refund.currency())
                || !("member-refund-" + attempt.getId()).equals(refund.attemptKey())
                || !paymentId.toString().equals(refund.memberPaymentId())
                || !actor.userId().toString().equals(refund.refundedBy())
                || (attempt.getStripeRefundId() != null && !attempt.getStripeRefundId().equals(refund.refundId()))
                || ("succeeded".equals(refund.status())
                    && charge.refundedMinor() < attempt.getRefundedMinor() + attempt.getAmountMinor())
                || (payment.getStatus() == PaymentStatus.REFUNDED && (!Objects.equals(payment.getStripeRefundId(), refund.refundId()) || !"succeeded".equals(refund.status())))
                || (attempt.getStatus() == MemberRefundAttemptEntity.Status.SUCCEEDED && !"succeeded".equals(refund.status()))
                || !("succeeded".equals(refund.status()) || "pending".equals(refund.status()) || "requires_action".equals(refund.status()))) throw required();
        return new Recovery(attempt, snapshot, refund);
    }

    private PaymentApprovalStore.Binding recoveryBinding(Scope scope, Long scopeId, PaymentApprovalActor actor,
                                                          Snapshot snapshot, MemberRefundAttemptEntity attempt) {
        var b = binding(scope, scopeId, actor, snapshot);
        return new PaymentApprovalStore.Binding(b.user(), b.session(), "MEMBER_REFUND_RECOVERY", b.scope(),
                attempt.getId().toString(), b.amount(), b.currency(), b.contents() + ":" + attempt.getId(), b.paymentMethod());
    }

    private MemberPaymentEntity readPaymentAndEscrow(Long paymentId, Long itemId) {
        var payment = payments.findOneByIdAndPaymentItemId(paymentId, itemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
        UUID escrowId = payment.getEscrowTransactionId();
        if (escrowId != null) {
            var escrow = escrows.findById(escrowId).orElseThrow(this::required);
            if (!Objects.equals(payment.getStripePaymentIntentId(), escrow.getStripePaymentIntentId())
                    || escrowRefundAttempts.existsByEscrowIdAndStatus(escrowId, EscrowRefundAttempt.Status.RESERVED)) {
                throw required();
            }
        }
        return payment;
    }

    /** 両返金入口で escrow → member payment の順にロックし、他方の実行中試行を拒否する。 */
    private MemberPaymentEntity lockPaymentAndEscrow(Long paymentId, Long itemId) {
        var initial = payments.findOneByIdAndPaymentItemId(paymentId, itemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
        UUID escrowId = initial.getEscrowTransactionId();
        if (escrowId != null) {
            var escrow = escrows.findByIdForUpdate(escrowId).orElseThrow(this::required);
            if (!Objects.equals(initial.getStripePaymentIntentId(), escrow.getStripePaymentIntentId())
                    || !escrowRefundAttempts.findCurrentForUpdate(escrowId, EscrowRefundAttempt.Status.RESERVED).isEmpty()) throw required();
        }
        var locked = payments.findForRefundUpdate(paymentId, itemId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
        if (!Objects.equals(escrowId, locked.getEscrowTransactionId())) throw required();
        return locked;
    }

    private PaymentItemEntity authorize(Scope scope, Long scopeId, Long itemId, PaymentApprovalActor actor) {
        if (scope == null || scopeId == null || itemId == null || actor == null
                || actor.userId() == null || actor.sessionHash() == null || actor.sessionHash().isBlank()) throw required();
        access.checkAdminOrAboveForWrite(actor.userId(), scopeId, scope.name());
        return scope == Scope.TEAM ? items.findByIdAndTeamIdOrThrow(itemId, scopeId)
                : items.findByIdAndOrganizationIdOrThrow(itemId, scopeId);
    }

    private Snapshot snapshot(MemberPaymentEntity payment, PaymentItemEntity item) {
        validatePayment(payment);
        var charge = stripe.retrieveRefundableCharge(payment.getStripePaymentIntentId());
        return snapshotFromDraft(payment, item, charge);
    }

    private Snapshot snapshotFromDraft(MemberPaymentEntity payment, PaymentItemEntity item,
                                       StripePaymentProvider.RefundableCharge charge) {
        validatePayment(payment);
        if (!Objects.equals(payment.getStripePaymentIntentId(), charge.paymentIntentId())
                || charge.remainingMinor() <= 0 || payment.getCurrency() == null
                || !payment.getCurrency().equalsIgnoreCase(charge.currency())) throw required();
        return new Snapshot(payment, item, charge);
    }

    private void validatePayment(MemberPaymentEntity payment) {
        if (payment.getPaymentMethod() != PaymentMethod.STRIPE) {
            throw new BusinessException(PaymentErrorCode.MANUAL_PAYMENT_NOT_REFUNDABLE);
        }
        if (payment.getStatus() != PaymentStatus.PAID) throw required();
        // この旧入口は保存済み PI を用いる。PI がない既存取引に新たな返金経路を作らない。
        if (payment.getStripePaymentIntentId() == null) throw required();
    }

    private PaymentApprovalStore.Binding binding(Scope scope, Long scopeId, PaymentApprovalActor actor, Snapshot snapshot) {
        var p = snapshot.payment();
        var c = snapshot.charge();
        String contents = String.join(":", p.getId().toString(), p.getUserId().toString(),
                Objects.toString(p.getPayerUserId(), "none"), vault.hash(snapshot.item().getName()),
                c.paymentIntentId(), c.chargeId(), Long.toString(c.capturedMinor()),
                Long.toString(c.refundedMinor()), Objects.toString(c.transferId(), "none"),
                "REVERSE_TRANSFER_UNSET", "REFUND_APPLICATION_FEE_UNSET");
        return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "MEMBER_PAYMENT_REFUND",
                scope.name() + ":" + scopeId, p.getId().toString(), c.remainingMinor(), c.currency(), contents,
                "ORIGINAL_PAYMENT_METHOD");
    }

    private Reservation result(MemberRefundAttemptEntity a) {
        return new Reservation(a.getId(), a.getStripeChargeId(), a.getAmountMinor(), a.getStripeRefundId(), a.getStatus());
    }

    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
