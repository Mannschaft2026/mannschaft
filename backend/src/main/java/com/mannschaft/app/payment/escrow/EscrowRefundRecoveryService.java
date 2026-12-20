package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.*;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;

/** 結果不明の試行を元実行者が再認証し、Stripe の既存返金だけを照合する。 */
@Service
public class EscrowRefundRecoveryService {
    private final ConnectChargeService charges;
    private final EscrowRefundAttemptRepository attempts;
    private final MemberRefundAttemptRepository memberAttempts;
    private final PaymentApprovalService approvals;
    private final EscrowRefundQuoteStore quotes;
    private final NameResolverService names;
    private final StripePaymentProvider stripe;
    private final EscrowRefundApprovalService originals;
    private final EscrowRefundReauthorizationRepository histories;
    private final RefundRepository refunds;
    private final TransactionTemplate preparationTransaction;
    private final SecretTokenVault vault = new SecretTokenVault();

    public EscrowRefundRecoveryService(ConnectChargeService charges, EscrowRefundAttemptRepository attempts,
            MemberRefundAttemptRepository memberAttempts, PaymentApprovalService approvals, EscrowRefundQuoteStore quotes,
            NameResolverService names, StripePaymentProvider stripe, EscrowRefundApprovalService originals,
            EscrowRefundReauthorizationRepository histories, RefundRepository refunds,
            PlatformTransactionManager transactionManager) {
        this.charges = charges;
        this.attempts = attempts;
        this.memberAttempts = memberAttempts;
        this.approvals = approvals;
        this.quotes = quotes;
        this.names = names;
        this.stripe = stripe;
        this.originals = originals;
        this.histories = histories;
        this.refunds = refunds;
        this.preparationTransaction = new TransactionTemplate(transactionManager);
    }

    private record Details(EscrowRefundAttempt attempt, ConnectChargeService.RefundQuote quote,
                           StripePaymentProvider.EscrowRefundDetails refund) { }

    private record PreparedRecovery(UUID approvalId, ConnectChargeService.RefundQuote quote) { }

    public EscrowRefundApprovalService.Prepared prepare(UUID escrowId, PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        // 現権限・Stripe の正本確認と承認登録を同じロック内で完了する。表示は確定した見積のスコープから解決する。
        var prepared = Objects.requireNonNull(preparationTransaction.execute(status -> prepareForUpdate(escrowId, actor)));
        var q = prepared.quote();
        return new EscrowRefundApprovalService.Prepared(prepared.approvalId(), escrowId, "REFUND_RECOVERY", q.currency(),
                q.feeBearer(), q.settlementAmount(), q.stripeRefundAmount(), q.residualBefore(),
                scopeName(q.payerScopeKind(), q.payerScopeId()), scopeName(q.payeeScopeKind(), q.payeeScopeId()),
                q.sourceKind(), q.sourceId(), q.sourceParticipantId(), q.explicitTransferReversal(),
                q.reverseTransfer(), q.refundApplicationFee());
    }

    private PreparedRecovery prepareForUpdate(UUID escrowId, PaymentApprovalActor actor) {
        var details = details(escrowId, actor);
        var binding = binding(details, actor);
        UUID approvalId = approvals.prepare(binding);
        var quote = details.quote();
        quotes.save(approvalId, actor, escrowId, quote.transferId(), vault.hash(binding.toString()));
        return new PreparedRecovery(approvalId, quote);
    }

    @Transactional
    public PaymentApprovalStore.Binding currentBinding(UUID escrowId, UUID approvalId, PaymentApprovalActor actor) {
        var draft = quotes.require(approvalId, actor, escrowId);
        var details = details(escrowId, actor);
        var binding = binding(details, actor);
        if (!Objects.equals(draft.transferId(), details.quote().transferId())
                || !draft.contentsHash().equals(vault.hash(binding.toString()))) throw required();
        return binding;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ConnectChargeService.RefundResult recover(UUID escrowId, UUID approvalId, PaymentApprovalActor actor) {
        var draft = quotes.require(approvalId, actor, escrowId);
        // 履歴の読取前に escrow をロックし、同じ承認の並行要求が先行 commit を見落とさない。
        charges.previewRefundForUpdate(escrowId, null, FeeBearer.PAYER, actor.userId());
        var prior = histories.findByApprovalId(approvalId);
        if (prior.isPresent()) return replay(escrowId, approvalId, actor, draft, prior.get());
        var details = details(escrowId, actor);
        var binding = binding(details, actor);
        String hash = vault.hash(binding.toString());
        if (!Objects.equals(draft.transferId(), details.quote().transferId()) || !draft.contentsHash().equals(hash)) throw required();
        approvals.consume(approvalId, binding);
        histories.saveAndFlush(EscrowRefundReauthorizationEntity.builder().escrowRefundAttemptId(details.attempt().getId())
                .approvalId(approvalId).actorUserId(actor.userId()).bindingHash(binding.contents())
                .stripeRefundId(details.refund().refundId()).build());
        var a = details.attempt();
        var result = charges.recoverApprovedRefund(escrowId, a.getRequestedAmount(), a.getFeeBearer(), a.getReason(),
                a.getReasonDetail(), actor.userId(), details.quote(), a.getId(),
                new StripePaymentProvider.ConnectRefundInfo(details.refund().refundId(), details.refund().status()));
        a.complete(result);
        attempts.saveAndFlush(a);
        return result;
    }

    private Details details(UUID escrowId, PaymentApprovalActor actor) {
        if (escrowId == null || actor == null || actor.userId() == null || actor.sessionHash() == null) throw required();
        // escrow を最初にロックし、返金側の現権限をサービス内で再検証する。
        charges.previewRefundForUpdate(escrowId, null, FeeBearer.PAYER, actor.userId());
        if (memberAttempts.existsActiveForEscrow(escrowId, MemberRefundAttemptEntity.Status.FAILED)) throw required();
        var active = attempts.findActiveForUpdate(escrowId, List.of(EscrowRefundAttempt.Status.RESERVED));
        if (active.size() != 1) throw required();
        var a = active.get(0);
        if ((a.getStatus() != EscrowRefundAttempt.Status.RESERVED || a.getDispatchStartedAt() == null) || !"REFUND".equals(a.getOperation())
                || !actor.userId().equals(a.getActorUserId()) || a.getStripePaymentIntentId() == null
                || a.getStripeChargeId() == null || a.getStripeTransferId() == null || a.getRefundSequence() == null
                || a.getSettlementAmount() == null || a.getResidualBefore() == null || a.getStripeRefundAmount() == null
                || a.getCurrency() == null || a.getFeeBearer() == null || a.getStripeRefundedBefore() == null) throw required();
        var q = charges.previewRefundForUpdate(escrowId, a.getRequestedAmount(), a.getFeeBearer(), actor.userId())
                .withTransferId(a.getStripeTransferId());
        originals.requireRecoverySnapshot(a, q);
        if (!"REFUND".equals(q.operation()) || !Objects.equals(q.paymentIntentId(), a.getStripePaymentIntentId())
                || !Objects.equals(q.refundSequence(), a.getRefundSequence()) || !Objects.equals(q.settlementAmount(), a.getSettlementAmount())
                || !Objects.equals(q.residualBefore(), a.getResidualBefore()) || !Objects.equals(q.stripeRefundAmount(), a.getStripeRefundAmount())
                || !a.getCurrency().equalsIgnoreCase(q.currency()) || q.feeBearer() != a.getFeeBearer()) throw required();
        charges.verifyRefundTransfer(q.withTransferId(null), a.getStripeTransferId());
        var refund = verifyStripe(a, q);
        return new Details(a, q, refund);
    }

    private StripePaymentProvider.EscrowRefundDetails verifyStripe(EscrowRefundAttempt a,
            ConnectChargeService.RefundQuote q) {
        // PAYEE は application fee の返金が同じ Refund に対応することを正本から証明できるまで保留する。
        if (a.getFeeBearer() == FeeBearer.PAYEE) throw required();
        var charge = stripe.retrieveRefundableCharge(a.getStripePaymentIntentId());
        if (!a.getStripePaymentIntentId().equals(charge.paymentIntentId()) || !a.getStripeChargeId().equals(charge.chargeId())
                || !a.getStripeTransferId().equals(charge.transferId()) || charge.capturedMinor() != q.chargeAmount()
                || charge.refundedMinor() != a.getStripeRefundedBefore() + a.getStripeRefundAmount()
                || !a.getCurrency().equalsIgnoreCase(charge.currency())) throw required();
        var metadata = stripeEvidenceMetadata(a);
        var refund = stripe.findEscrowRefund(a.getStripePaymentIntentId(), a.getId().toString()).orElseThrow(this::required);
        if (!"succeeded".equals(refund.status()) || !a.getStripePaymentIntentId().equals(refund.paymentIntentId())
                || !a.getStripeChargeId().equals(refund.chargeId()) || a.getStripeRefundAmount() != refund.amountMinor()
                || !a.getCurrency().equalsIgnoreCase(refund.currency()) || !metadata.equals(refund.metadata())) throw required();
        if (a.getFeeBearer() == FeeBearer.PAYER) {
            if (refund.transferReversalId() != null) throw required();
            var reversal = stripe.findEscrowReversal(a.getStripeTransferId(), a.getId().toString()).orElseThrow(this::required);
            if (!a.getStripeTransferId().equals(reversal.transferId()) || a.getSettlementAmount() != reversal.amountMinor()
                    || !a.getCurrency().equalsIgnoreCase(reversal.currency()) || !metadata.equals(reversal.metadata())) throw required();
        } else {
            if (refund.transferReversalId() == null || refund.transferReversalId().isBlank()) throw required();
            var reversal = stripe.retrieveEscrowReversal(a.getStripeTransferId(), refund.transferReversalId());
            if (!refund.transferReversalId().equals(reversal.reversalId())
                    || !a.getStripeTransferId().equals(reversal.transferId()) || reversal.amountMinor() <= 0
                    || !a.getCurrency().equalsIgnoreCase(reversal.currency())) throw required();
        }
        return refund;
    }

    static Map<String, String> stripeEvidenceMetadata(EscrowRefundAttempt attempt) {
        return Map.of("mannschaftEscrowRefundAttempt", attempt.getId().toString(),
                "mannschaftEscrowId", attempt.getEscrowId().toString(),
                "mannschaftRefundActor", attempt.getActorUserId().toString(),
                "mannschaftFeeBearer", attempt.getFeeBearer().name(),
                "mannschaftRefundSequence", attempt.getRefundSequence().toString());
    }

    private ConnectChargeService.RefundResult replay(UUID escrowId, UUID approvalId, PaymentApprovalActor actor,
            EscrowRefundQuoteStore.Draft draft, EscrowRefundReauthorizationEntity history) {
        if (!Objects.equals(history.getActorUserId(), actor.userId())
                || history.getStripeRefundId() == null) throw required();
        var current = charges.previewRefundForUpdate(escrowId, null, FeeBearer.PAYER, actor.userId());
        var a = attempts.findByIdForUpdate(history.getEscrowRefundAttemptId()).orElseThrow(this::required);
        if (!escrowId.equals(a.getEscrowId()) || !actor.userId().equals(a.getActorUserId())
                || a.getStatus() != EscrowRefundAttempt.Status.COMPLETED || a.getResultStatus() == null
                || a.getRefundedAmount() == null || a.getResidualAmount() == null || a.getStripeRefundedBefore() == null
                || a.getStripePaymentIntentId() == null || a.getStripeChargeId() == null || a.getStripeTransferId() == null
                || a.getRefundSequence() == null || a.getSettlementAmount() == null || a.getStripeRefundAmount() == null
                || a.getFeeBearer() == null || a.getCurrency() == null) throw required();
        originals.requireRecoveryIdentity(a, current);
        if (!Objects.equals(draft.transferId(), a.getStripeTransferId())
                || !a.getStripeTransferId().equals(stripe.resolveTransferIdFromPaymentIntent(a.getStripePaymentIntentId()))
                || !Objects.equals(current.payeeStripeAccountId(), stripe.retrieveTransferDestination(a.getStripeTransferId()))) throw required();
        var refund = verifyStripe(a, current);
        if (!history.getStripeRefundId().equals(refund.refundId())) throw required();
        var binding = binding(new Details(a, current, refund), actor);
        String hash = vault.hash(binding.toString());
        // SQLに書くのはセッションに依存しない明細正本。既存行の全体ハッシュも元の短命承認で検証する。
        if (!(Objects.equals(history.getBindingHash(), binding.contents()) || Objects.equals(history.getBindingHash(), hash))
                || !draft.contentsHash().equals(hash)) throw required();
        approvals.requireConsumed(approvalId, binding);
        var persisted = refunds.findByStripeRefundId(refund.refundId()).orElseThrow(this::required);
        if (!escrowId.equals(persisted.getEscrowTransactionId()) || !a.getSettlementAmount().equals(persisted.getAmount())
                || (persisted.getEscrowRefundAttemptId() != null && !a.getId().equals(persisted.getEscrowRefundAttemptId()))
                || !a.getCurrency().equalsIgnoreCase(persisted.getCurrency()) || !actor.userId().equals(persisted.getRefundedByUserId())
                || persisted.getStatus() != RefundStatus.SUCCEEDED) throw required();
        return new ConnectChargeService.RefundResult(escrowId, a.getResultStatus(), a.getRefundedAmount(), a.getResidualAmount());
    }

    private PaymentApprovalStore.Binding binding(Details d, PaymentApprovalActor actor) {
        var a = d.attempt();
        return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "ESCROW_REFUND_RECOVERY",
                "ESCROW:" + a.getEscrowId(), a.getId().toString(), a.getStripeRefundAmount(), a.getCurrency(),
                vault.hash(a.getBindingHash() + ":" + a.getIdentityHash() + ":" + d.refund().refundId()), "ORIGINAL_PAYMENT_METHOD");
    }
    private String scopeName(ScopeKind kind, Long id) {
        if (kind == null || id == null) throw required();
        return switch (kind) {
            case USER -> names.resolveUserDisplayName(id);
            case TEAM -> names.resolveScopeName("TEAM", id);
            case ORG -> names.resolveScopeName("ORGANIZATION", id);
        };
    }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
