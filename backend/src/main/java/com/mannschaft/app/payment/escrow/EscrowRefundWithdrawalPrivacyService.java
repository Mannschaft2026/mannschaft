package com.mannschaft.app.payment.escrow;

import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 個別の結果と取引の一致を確認できる返金の認証情報を退会時に消去する。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundWithdrawalPrivacyService {
    private final JdbcTemplate jdbc;

    /** 結果不明の試行や照合できない証明が残る場合は退会処理を再試行できるようにする。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean clearForWithdrawal(long userId) {
        // 送信と同じ行を先にロックする。保留中の試行に書き込まず、完了行の個別返金だけを照合する。
        var attempts = jdbc.query("""
                SELECT id, escrow_id, status, dispatch_started_at IS NOT NULL AS dispatched,
                       settlement_amount, currency
                FROM escrow_refund_attempts
                WHERE actor_user_id = ? AND operation = 'REFUND'
                ORDER BY id FOR UPDATE
                """, (row, index) -> new Attempt(row.getBytes("id"), row.getBytes("escrow_id"),
                row.getString("status"), row.getBoolean("dispatched"),
                row.getObject("settlement_amount", Long.class), row.getString("currency")), userId);
        boolean allResolved = true;
        for (var attempt : attempts) {
            var refund = terminalRefund(attempt, userId);
            if (refund.isEmpty()) {
                allResolved = false;
                continue;
            }
            clearTerminalIdentity(attempt, refund.get(), userId);
        }
        return allResolved && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM escrow_refund_reauthorizations WHERE actor_user_id = ?)
                """, Boolean.class, userId));
    }

    /** 退会再試行の受付では外部照会せず、未確定の返金があるかだけ判定する。 */
    public boolean hasUnresolvedRefunds(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM escrow_refund_attempts a
                    WHERE a.actor_user_id = ? AND a.operation = 'REFUND' AND NOT EXISTS (
                        SELECT 1 FROM refunds r
                        WHERE a.status = 'COMPLETED' AND a.dispatch_started_at IS NOT NULL
                          AND r.escrow_refund_attempt_id = a.id AND r.escrow_transaction_id = a.escrow_id
                          AND r.refunded_by_user_id = a.actor_user_id AND r.amount = a.settlement_amount
                          AND UPPER(r.currency) = UPPER(a.currency) AND r.stripe_refund_id <> ''
                          AND r.status IN ('SUCCEEDED', 'FAILED')
                    )
                )
                """, Boolean.class, userId));
    }

    private Optional<TerminalRefund> terminalRefund(Attempt attempt, long userId) {
        if (!"COMPLETED".equals(attempt.status()) || !attempt.dispatched()
                || attempt.amount() == null || attempt.amount() <= 0 || attempt.currency() == null) {
            return Optional.empty();
        }
        return DataAccessUtils.optionalResult(jdbc.query("""
                SELECT stripe_refund_id, status FROM refunds
                WHERE escrow_refund_attempt_id = ? AND escrow_transaction_id = ? AND refunded_by_user_id = ?
                  AND amount = ? AND UPPER(currency) = UPPER(?) AND stripe_refund_id <> ''
                  AND status IN ('SUCCEEDED', 'FAILED')
                FOR UPDATE
                """, (row, index) -> new TerminalRefund(row.getString("stripe_refund_id"),
                "FAILED".equals(row.getString("status"))),
                attempt.id(), attempt.escrowId(), userId, attempt.amount(), attempt.currency()));
    }

    private void clearTerminalIdentity(Attempt attempt, TerminalRefund refund, long userId) {
        jdbc.update("""
                DELETE FROM escrow_refund_reauthorizations
                WHERE escrow_refund_attempt_id = ? AND actor_user_id = ?
                  AND CAST(stripe_refund_id AS BINARY(100)) = CAST(? AS BINARY(100))
                """, attempt.id(), userId, refund.stripeRefundId());
        if (refund.failed()) {
            jdbc.update("""
                    UPDATE escrow_refund_attempts
                    SET actor_user_id = NULL, session_hash = NULL, reason_detail = NULL
                    WHERE id = ?
                    """, attempt.id());
            jdbc.update("""
                    UPDATE refunds SET refunded_by_user_id = NULL, reason_detail = NULL
                    WHERE escrow_refund_attempt_id = ?
                    """, attempt.id());
        } else {
            jdbc.update("""
                    UPDATE escrow_refund_attempts SET session_hash = NULL
                    WHERE id = ? AND session_hash IS NOT NULL
                    """, attempt.id());
        }
    }

    private record Attempt(byte[] id, byte[] escrowId, String status, boolean dispatched, Long amount, String currency) {}
    private record TerminalRefund(String stripeRefundId, boolean failed) {}
}
