package com.mannschaft.app.tournament.fee;

import java.math.BigDecimal;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** チーム大会費の署名済みCheckout情報を、永続済み試行の正本と照合する。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TournamentTeamFeeWebhookVerifier {
    private final TournamentTeamFeeAttemptRepository attempts;

    public boolean matches(Long paymentId, BigDecimal expectedAmount, String sessionId, String customerId,
                           String currency, Long actualAmount, String checkoutReference) {
        var attempt = attempts.findByMemberPaymentId(paymentId).orElse(null);
        if (attempt == null || expectedAmount == null || actualAmount == null) return false;
        return (attempt.getStripeSessionId() == null || attempt.getStripeSessionId().equals(sessionId))
                && expectedAmount.compareTo(BigDecimal.valueOf(actualAmount)) == 0
                && "JPY".equalsIgnoreCase(currency)
                && TournamentTeamFeeWithdrawalPrivacyService.matchesCustomer(attempt.getStripeCustomerId(), customerId)
                && Objects.equals("team-fee-" + attempt.getApprovalId(), checkoutReference);
    }
}
