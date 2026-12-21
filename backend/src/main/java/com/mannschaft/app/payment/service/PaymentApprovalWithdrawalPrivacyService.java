package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.UserConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 会費の会計正本を維持し、退会者の承認とカード登録の一時情報を消去する。 */
@Service
@RequiredArgsConstructor
public class PaymentApprovalWithdrawalPrivacyService {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void clearForWithdrawal(long userId) {
        long sentinel = UserConstants.SENTINEL_USER_ID;
        if (userId == sentinel) {
            throw new IllegalArgumentException("退会者のIDを指定してください");
        }
        // 親の承認内容は明細全体に束縛される。一明細でも退会者が関われば全体の再実行情報を消す。
        var batches = jdbc.queryForList("""
                SELECT attempt.approval_id
                FROM member_payment_batch_approval_attempts attempt
                WHERE attempt.payer_user_id = ? OR EXISTS (
                    SELECT 1 FROM member_payment_batch_approval_lines line
                    WHERE line.approval_id = attempt.approval_id AND line.beneficiary_user_id = ?
                )
                ORDER BY attempt.approval_id FOR UPDATE
                """, String.class, userId, userId);
        // 送信開始済みかつ受益者が現存する義務枠は維持し、別の払い手による重複起票を防ぐ。
        jdbc.update("""
                UPDATE member_payment_approval_attempts
                SET active_obligation = CASE WHEN attempt_state = 'RESERVED' OR beneficiary_user_id = ?
                        THEN NULL ELSE active_obligation END,
                    attempt_state = CASE WHEN attempt_state = 'RESERVED' THEN 'ABANDONED' ELSE attempt_state END,
                    payer_user_id = CASE WHEN payer_user_id = ? THEN ? ELSE payer_user_id END,
                    beneficiary_user_id = CASE WHEN beneficiary_user_id = ? THEN ? ELSE beneficiary_user_id END,
                    session_hash = '', client_key_hash = '', binding_json = 'null', snapshot_json = 'null'
                WHERE payer_user_id = ? OR beneficiary_user_id = ?
                """, userId, userId, sentinel, userId, sentinel, userId, userId);
        if (!batches.isEmpty()) {
            var arguments = batches.stream().map(id -> new Object[]{id}).toList();
            // 個別試行にも親の束縛が複写されている。別の受益者の個別試行にも退会者の情報が残る。
            jdbc.batchUpdate("""
                    UPDATE member_payment_approval_attempts
                    SET active_obligation = CASE WHEN attempt_state = 'RESERVED' THEN NULL ELSE active_obligation END,
                        attempt_state = CASE WHEN attempt_state = 'RESERVED' THEN 'ABANDONED' ELSE attempt_state END,
                        session_hash = '', client_key_hash = '', binding_json = 'null', snapshot_json = 'null'
                    WHERE approval_id IN (
                        SELECT line_id FROM member_payment_batch_approval_lines WHERE approval_id = ?
                    )
                    """, arguments);
            jdbc.batchUpdate("DELETE FROM member_payment_batch_approval_lines WHERE approval_id = ?", arguments);
            jdbc.batchUpdate("DELETE FROM member_payment_batch_approval_attempts WHERE approval_id = ?", arguments);
        }
        // Stripe 顧客に紐付く前の仮登録には顧客外部キーの CASCADE が働かない。
        jdbc.update("DELETE FROM membership_card_setups WHERE user_id = ?", userId);
    }
}
