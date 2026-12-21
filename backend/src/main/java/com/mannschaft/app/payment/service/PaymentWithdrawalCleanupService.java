package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.UserConstants;
import com.mannschaft.app.payment.escrow.EscrowRefundWithdrawalPrivacyService;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 退会した利用者に紐づく決済情報を消去し、会計記録を保全する。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentWithdrawalCleanupService {
    private final MemberPaymentRepository memberPaymentRepository;
    private final StripeCustomerRepository stripeCustomerRepository;
    private final MemberRefundWithdrawalPrivacyService refundPrivacy;
    private final EscrowRefundWithdrawalPrivacyService escrowRefundPrivacy;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean clearForWithdrawal(Long userId) {
        // エスクロー返金を会費行のロックより先に照合する。
        boolean escrowRefundsCleared = clearEscrowRefunds(userId);
        boolean sentinelizeFailed = false;
        boolean stripeFailed = false;

        try {
            memberPaymentRepository.anonymizeUserId(userId, UserConstants.SENTINEL_USER_ID);
        } catch (Exception e) {
            sentinelizeFailed = true;
            log.warn("payment purge: member_payments センチネル化失敗 userId={}", userId, e);
        }

        try {
            var stripeCustomerOpt = stripeCustomerRepository.findByUserId(userId);
            if (stripeCustomerOpt.isPresent()) {
                stripeCustomerRepository.delete(stripeCustomerOpt.get());
            }
        } catch (Exception e) {
            stripeFailed = true;
            log.warn("payment purge: stripe_customers 削除失敗 userId={}", userId, e);
        }

        boolean refundsCleared = clearResolvedRefunds(userId);
        return !sentinelizeFailed && !stripeFailed && refundsCleared && escrowRefundsCleared;
    }

    public boolean hasUnresolvedRefunds(long userId) {
        return refundPrivacy.hasUnresolvedRefunds(userId) || escrowRefundPrivacy.hasUnresolvedRefunds(userId);
    }

    private boolean clearEscrowRefunds(long userId) {
        try {
            return escrowRefundPrivacy.clearForWithdrawal(userId);
        } catch (RuntimeException failure) {
            log.warn("payment purge: エスクロー返金の照合済み参照を消去できません userId={}", userId, failure);
            return false;
        }
    }

    private boolean clearResolvedRefunds(long userId) {
        try {
            return refundPrivacy.clearResolvedForWithdrawal(userId);
        } catch (RuntimeException failure) {
            log.warn("payment purge: 会費返金の照合済み参照を消去できません userId={}", userId, failure);
            return false;
        }
    }
}
