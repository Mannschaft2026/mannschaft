package com.mannschaft.app.payment.escrow;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 個別の決着と取引の一致を確認できる返金から、退会後に不要な個人情報を取り除く。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundWithdrawalPrivacyService {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void clearSucceededForWithdrawal(long userId) {
        // 会計監査に必要な試行・返金行の操作者は残す。再認証は元の署名付き返金と一致する行だけ消去。
        jdbc.update("""
                DELETE FROM escrow_refund_reauthorizations AS proof
                WHERE proof.actor_user_id = ?
                  AND EXISTS (
                    SELECT 1
                    FROM escrow_refund_attempts AS attempt
                    JOIN refunds AS refund ON refund.escrow_refund_attempt_id = attempt.id
                        AND refund.escrow_transaction_id = attempt.escrow_id
                        AND refund.refunded_by_user_id = attempt.actor_user_id
                    WHERE attempt.id = proof.escrow_refund_attempt_id
                      AND attempt.actor_user_id = proof.actor_user_id
                      AND attempt.operation = 'REFUND' AND attempt.status = 'COMPLETED'
                      AND attempt.dispatch_started_at IS NOT NULL AND refund.status = 'SUCCEEDED'
                      AND CAST(refund.stripe_refund_id AS BINARY(100)) = CAST(proof.stripe_refund_id AS BINARY(100))
                  )
                """, userId);
        jdbc.update("""
                UPDATE escrow_refund_attempts AS attempt
                SET session_hash = NULL
                WHERE attempt.actor_user_id = ? AND attempt.session_hash IS NOT NULL
                  AND attempt.operation = 'REFUND' AND attempt.status = 'COMPLETED'
                  AND attempt.dispatch_started_at IS NOT NULL
                  AND EXISTS (
                    SELECT 1
                    FROM refunds AS refund
                    WHERE refund.escrow_refund_attempt_id = attempt.id
                      AND refund.escrow_transaction_id = attempt.escrow_id
                      AND refund.refunded_by_user_id = attempt.actor_user_id AND refund.status = 'SUCCEEDED'
                  )
                """, userId);
    }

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
