package com.mannschaft.app.payment.escrow;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 個別の失敗確定と取引の一致を確認できる返金の、退会時匿名化を行う。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundWithdrawalPrivacyService {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void clearFailedForWithdrawal(long userId) {
        // 対応不明・受付だけ完了した返金には触れない。台帳と試行を同時に匿名化する。
        jdbc.update("""
                UPDATE escrow_refund_attempts AS attempt
                JOIN refunds AS refund ON refund.escrow_refund_attempt_id = attempt.id
                    AND refund.escrow_transaction_id = attempt.escrow_id
                    AND refund.refunded_by_user_id = attempt.actor_user_id
                SET attempt.actor_user_id = NULL, attempt.session_hash = NULL, attempt.reason_detail = NULL,
                    attempt.updated_at = UTC_TIMESTAMP(6),
                    refund.refunded_by_user_id = NULL, refund.reason_detail = NULL
                WHERE attempt.actor_user_id = ? AND attempt.operation = 'REFUND'
                    AND attempt.status = 'COMPLETED' AND attempt.dispatch_started_at IS NOT NULL
                    AND refund.status = 'FAILED'
                """, userId);
    }
}
