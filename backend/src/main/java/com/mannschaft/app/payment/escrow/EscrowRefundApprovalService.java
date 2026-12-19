package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 受取側管理権限と、実際に Stripe へ送る返金内容を承認へ束縛する。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundApprovalService {
    private final ConnectChargeService charges;
    private final EscrowRefundAttemptRepository attempts;
    private final MemberRefundAttemptRepository memberRefundAttempts;
    private final PaymentApprovalService approvals;
    private final EscrowRefundQuoteStore quotes;
    private final NameResolverService names;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Request(Long amount, FeeBearer feeBearer, String reason, String reasonDetail) { }
    public record LockedAttempt(EscrowRefundAttempt attempt, ConnectChargeService.RefundQuote quote) { }
    public record Prepared(UUID transactionId, UUID escrowId, String operation, String currency,
                           FeeBearer feeBearer, Long settlementAmount, Long stripeRefundAmount, Long residualBefore,
                           String payerName, String payeeName, EscrowSourceKind sourceKind, Long sourceId,
                           Long sourceParticipantId, boolean explicitTransferReversal,
                           boolean reverseTransfer, boolean refundApplicationFee) { }

    public Prepared prepare(UUID escrowId, Request request, PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var normalized = normalize(request);
        var quote = charges.previewRefund(escrowId, normalized.amount(), normalized.feeBearer(), actor.userId());
        UUID id = approvals.prepare(binding(quote, normalized, actor));
        quotes.save(id, actor, escrowId, quote.transferId(), contents(quote, normalized));
        return new Prepared(id, escrowId, quote.operation(), quote.currency(), quote.feeBearer(),
                quote.settlementAmount(), quote.stripeRefundAmount(), quote.residualBefore(),
                scopeName(quote.payerScopeKind(), quote.payerScopeId()), scopeName(quote.payeeScopeKind(), quote.payeeScopeId()),
                quote.sourceKind(), quote.sourceId(), quote.sourceParticipantId(), quote.explicitTransferReversal(),
                quote.reverseTransfer(), quote.refundApplicationFee());
    }

    public PaymentApprovalStore.ApprovalBinding currentBinding(UUID escrowId, UUID approvalId, Request request,
                                                                PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var normalized = normalize(request);
        var draft = quotes.require(approvalId, actor, escrowId);
        var quote = charges.previewRefundWithoutTransfer(escrowId, normalized.amount(), normalized.feeBearer(), actor.userId())
                .withTransferId(draft.transferId());
        requireDraft(draft, quote, normalized);
        return binding(quote, normalized, actor);
    }

    /** 新規予約は外部送信より先に commit し、同じ escrow の同時実行を禁止する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID reserve(UUID escrowId, UUID approvalId, Request request, PaymentApprovalActor actor) {
        var normalized = normalize(request);
        var draft = quotes.require(approvalId, actor, escrowId);
        // 先に escrow をロックする。完了後は残額が変わるため、完了結果の再取得には元の額を再適用しない。
        var current = charges.previewRefundForUpdate(escrowId, null, normalized.feeBearer(), actor.userId());
        if (memberRefundAttempts.existsActiveForEscrow(escrowId, MemberRefundAttemptEntity.Status.FAILED)) throw required();
        if (approvalId == null) throw required();
        var existing = attempts.findByApprovalId(approvalId);
        if (existing.isPresent()) {
            var attempt = existing.get();
            var quote = attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED
                    ? charges.previewRefundForUpdate(escrowId, normalized.amount(), normalized.feeBearer(), actor.userId())
                            .withTransferId(draft.transferId()) : current;
            validateExisting(attempt, quote, normalized, actor);
            if (attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED) {
                requireDraft(draft, quote, normalized);
                charges.verifyRefundTransfer(quote.withTransferId(null), draft.transferId());
            }
            return attempt.getId();
        }
        if (attempts.existsByEscrowIdAndStatus(escrowId, EscrowRefundAttempt.Status.RESERVED)) throw required();
        var quote = charges.previewRefundForUpdate(escrowId, normalized.amount(), normalized.feeBearer(), actor.userId())
                .withTransferId(draft.transferId());
        requireDraft(draft, quote, normalized);
        var binding = binding(quote, normalized, actor);
        approvals.consume(approvalId, binding);
        charges.verifyRefundTransfer(quote.withTransferId(null), draft.transferId());
        var attempt = attempts.saveAndFlush(EscrowRefundAttempt.builder().approvalId(approvalId).escrowId(escrowId)
                .actorUserId(actor.userId()).sessionHash(actor.sessionHash())
                .bindingHash(contents(quote, normalized)).identityHash(identity(quote))
                .operation(quote.operation()).currency(quote.currency()).stripeRefundAmount(quote.stripeRefundAmount())
                .requestedAmount(normalized.amount()).feeBearer(normalized.feeBearer()).reason(normalized.reason())
                .reasonDetail(normalized.reasonDetail()).status(EscrowRefundAttempt.Status.RESERVED).build());
        return attempt.getId();
    }

    /** 返金送信 transaction で既存試行と現在の認可・正本をロックして再照合する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAttempt lockApproved(UUID escrowId, UUID approvalId, Request request, PaymentApprovalActor actor) {
        var normalized = normalize(request);
        var draft = quotes.require(approvalId, actor, escrowId);
        var current = charges.previewRefundForUpdate(escrowId, null, normalized.feeBearer(), actor.userId());
        if (memberRefundAttempts.existsActiveForEscrow(escrowId, MemberRefundAttemptEntity.Status.FAILED)) throw required();
        if (approvalId == null) throw required();
        var attempt = attempts.findByApprovalId(approvalId).orElseThrow(this::required);
        var quote = attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED
                ? charges.previewRefundForUpdate(escrowId, normalized.amount(), normalized.feeBearer(), actor.userId())
                        .withTransferId(draft.transferId()) : current;
        validateExisting(attempt, quote, normalized, actor);
        if (attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED) {
            requireDraft(draft, quote, normalized);
            quote = charges.verifyRefundTransfer(quote.withTransferId(null), draft.transferId());
        }
        return new LockedAttempt(attempt, quote);
    }

    private void requireDraft(EscrowRefundQuoteStore.Draft draft, ConnectChargeService.RefundQuote quote, Request request) {
        if (("REFUND".equals(quote.operation()) && (draft.transferId() == null || draft.transferId().isBlank()))
                || !draft.contentsHash().equals(contents(quote, request))) throw required();
    }

    private void validateExisting(EscrowRefundAttempt attempt, ConnectChargeService.RefundQuote quote,
                                  Request request, PaymentApprovalActor actor) {
        if (!attempt.getEscrowId().equals(quote.escrowId()) || !attempt.getActorUserId().equals(actor.userId())
                || !attempt.getSessionHash().equals(actor.sessionHash()) || !attempt.getIdentityHash().equals(identity(quote))
                || !Objects.equals(attempt.getRequestedAmount(), request.amount()) || attempt.getFeeBearer() != request.feeBearer()
                || !Objects.equals(attempt.getReason(), request.reason())
                || !Objects.equals(attempt.getReasonDetail(), request.reasonDetail())) throw required();
        if (attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED
                && !attempt.getBindingHash().equals(contents(quote, request))) throw required();
        approvals.requireConsumed(attempt.getApprovalId(), binding(attempt, actor));
    }

    private PaymentApprovalStore.ApprovalBinding binding(ConnectChargeService.RefundQuote quote, Request request,
                                                         PaymentApprovalActor actor) {
        return binding(quote.escrowId(), quote.operation(), quote.currency(), quote.stripeRefundAmount(),
                contents(quote, request), actor);
    }

    private PaymentApprovalStore.ApprovalBinding binding(EscrowRefundAttempt attempt, PaymentApprovalActor actor) {
        return binding(attempt.getEscrowId(), attempt.getOperation(), attempt.getCurrency(),
                attempt.getStripeRefundAmount(), attempt.getBindingHash(), actor);
    }

    private PaymentApprovalStore.ApprovalBinding binding(UUID escrowId, String operation, String currency, Long amount,
                                                         String contents, PaymentApprovalActor actor) {
        String scope = "ESCROW:" + escrowId;
        if ("REFUND".equals(operation)) {
            if (amount == null || amount <= 0 || currency == null || currency.isBlank()) throw required();
            return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "ESCROW_REFUND",
                    scope, escrowId.toString(), amount, currency, contents, "ORIGINAL_PAYMENT_METHOD");
        }
        return new PaymentApprovalStore.ActionBinding(actor.userId().toString(), actor.sessionHash(),
                "ESCROW_REFUND_" + operation, scope, escrowId.toString(), contents);
    }

    private String contents(ConnectChargeService.RefundQuote quote, Request request) {
        return vault.hash(quote.toString() + "\u0000" + Objects.toString(request.amount(), "none") + "\u0000"
                + request.feeBearer() + "\u0000" + nullableText(request.reason()) + "\u0000"
                + nullableText(request.reasonDetail()));
    }

    private String nullableText(String value) {
        return value == null ? "N" : "S" + vault.hash(value);
    }

    private String identity(ConnectChargeService.RefundQuote q) {
        return vault.hash(q.escrowId() + ":" + q.paymentIntentId() + ":" + q.payeeAccountId() + ":"
                + q.payerScopeKind() + ":" + q.payerScopeId() + ":" + q.sourceKind() + ":" + q.sourceId() + ":"
                + q.sourceParticipantId() + ":" + q.payeeScopeKind() + ":" + q.payeeScopeId() + ":" + q.payeeStripeAccountId());
    }

    private Request normalize(Request request) {
        if (request == null) throw required();
        return new Request(request.amount(), request.feeBearer() == null ? FeeBearer.PAYER : request.feeBearer(),
                request.reason(), request.reasonDetail());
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
