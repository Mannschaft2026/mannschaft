package com.mannschaft.app.payment.escrow;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 返金行とエスクローの状態、借貸一致の仕訳を同じDBトランザクションに記帳する。 */
@Service
@RequiredArgsConstructor
class EscrowRefundAccounting {
    private final EscrowTransactionRepository escrows;
    private final RefundRepository refunds;
    private final LedgerEntryRepository ledger;

    @Transactional(propagation = Propagation.MANDATORY)
    public ConnectChargeService.RefundResult record(EscrowTransactionEntity escrow, RefundEntity refund,
            List<LedgerEntryEntity> entries, long residualBefore) {
        return recordRefund(escrow, refund, entries, residualBefore);
    }

    /** 対象エスクローと試行をロックし、外部の成立証拠と保存済み内容を確認した退会処理専用。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ConnectChargeService.RefundResult> recordUnrecordedPayerRefund(EscrowTransactionEntity escrow,
            EscrowRefundAttempt attempt, EscrowRefundWithdrawalEvidenceService.Succeeded evidence) {
        var refundId = evidence.refund().refundId();
        var existing = refunds.findByEscrowTransactionId(escrow.getId());
        long residual = escrow.getAmount() - escrow.getApplicationFeeAmount() - sumRefundedTransferAmount(existing);
        if (!(escrow.getStatus() == EscrowStatus.CAPTURED || escrow.getStatus() == EscrowStatus.PARTIALLY_REFUNDED)
                || attempt.getStatus() != EscrowRefundAttempt.Status.RESERVED || attempt.getFeeBearer() != FeeBearer.PAYER
                || attempt.getPayerDispatchStage() != EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED
                || !Objects.equals(attempt.getStripeTransferReversalId(), evidence.reversal().reversalId())
                || !Objects.equals(attempt.getRefundSequence(), existing.size() + 1)
                || !Objects.equals(attempt.getResidualBefore(), residual) || residual < evidence.refund().amountMinor()
                || refunds.findByStripeRefundId(refundId).isPresent() || refunds.findByEscrowRefundAttemptId(attempt.getId()).isPresent()) {
            return Optional.empty();
        }
        long amount = attempt.getSettlementAmount();
        var refund = RefundEntity.builder().escrowTransactionId(escrow.getId()).escrowRefundAttemptId(attempt.getId())
                .stripeRefundId(refundId).refundedByUserId(attempt.getActorUserId()).currency(escrow.getCurrency())
                .amount(amount).reason(effectiveReason(attempt.getReason())).reasonDetail(attempt.getReasonDetail())
                .status(RefundStatus.SUCCEEDED).build();
        return Optional.of(recordRefund(escrow, refund, payerEntries(escrow, amount, refundId), residual));
    }

    private ConnectChargeService.RefundResult recordRefund(EscrowTransactionEntity escrow, RefundEntity refund,
            List<LedgerEntryEntity> entries, long residualBefore) {
        long residualAfter = residualBefore - refund.getAmount();
        refunds.save(refund);
        escrow.setStatus(residualAfter == 0 ? EscrowStatus.REFUNDED : EscrowStatus.PARTIALLY_REFUNDED);
        escrows.save(escrow);
        ledger.saveAll(entries);
        return new ConnectChargeService.RefundResult(escrow.getId(), escrow.getStatus(), refund.getAmount(), residualAfter);
    }

    static String effectiveReason(String reason) {
        return (reason != null && !reason.isBlank()) ? reason : "requested_by_customer";
    }

    static List<LedgerEntryEntity> payerEntries(EscrowTransactionEntity escrow, long amount, String refundId) {
        return LedgerEntryBuilder.forTransaction(escrow.getId(), escrow.getCurrency())
                .debit(LedgerEntryType.REFUND, LedgerAccount.PAYEE, amount, refundId)
                .credit(LedgerEntryType.REFUND, LedgerAccount.PAYER, amount, refundId)
                .build();
    }

    static long sumRefundedTransferAmount(List<RefundEntity> existing) {
        return existing.stream().filter(refund -> refund.getStatus() != RefundStatus.FAILED)
                .mapToLong(RefundEntity::getAmount).sum();
    }
}
