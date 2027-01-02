package com.mannschaft.app.payment.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Erases transient references for verified terminal member refunds and cancels unsent reservations. */
@Service
@RequiredArgsConstructor
public class MemberRefundWithdrawalPrivacyService {
    private final JdbcTemplate jdbc;

    /**
     * Retains the original operator of a successful refund as accounting evidence.
     * An unresolved refund stays eligible for reconciliation, so the withdrawal cleanup remains pending.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean clearResolvedForWithdrawal(long userId) {
        // The sender locks this same row before moving RESERVED to SENDING.
        jdbc.update("""
                UPDATE member_refund_attempts
                SET status = 'FAILED', actor_user_id = NULL, session_hash = NULL, binding_hash = NULL,
                    updated_at = UTC_TIMESTAMP(6)
                WHERE actor_user_id = ? AND status = 'RESERVED'
                """, userId);
        jdbc.update("""
                UPDATE member_refund_attempts
                SET actor_user_id = CASE WHEN status = 'SUCCEEDED' THEN actor_user_id ELSE NULL END,
                    session_hash = NULL, binding_hash = NULL
                WHERE actor_user_id = ? AND status IN ('SUCCEEDED', 'FAILED')
                  AND (status = 'FAILED' OR session_hash IS NOT NULL OR binding_hash IS NOT NULL)
                """, userId);
        jdbc.update("""
                UPDATE member_refund_reauthorizations AS proof
                JOIN member_refund_attempts AS attempt ON attempt.id = proof.member_refund_attempt_id
                SET proof.actor_user_id = NULL, proof.session_hash = NULL, proof.binding_hash = NULL
                WHERE proof.actor_user_id = ? AND attempt.status IN ('SUCCEEDED', 'FAILED')
                """, userId);
        return !hasUnresolvedRefunds(userId);
    }

    public boolean hasUnresolvedRefunds(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM member_refund_attempts
                    WHERE actor_user_id = ? AND status NOT IN ('SUCCEEDED', 'FAILED')
                    UNION ALL
                    SELECT 1 FROM member_refund_reauthorizations AS proof
                    JOIN member_refund_attempts AS attempt ON attempt.id = proof.member_refund_attempt_id
                    WHERE proof.actor_user_id = ? AND attempt.status NOT IN ('SUCCEEDED', 'FAILED')
                )
                """, Boolean.class, userId, userId));
    }
}
