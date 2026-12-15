package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.RevocationReason;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.State;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

/** 保存カードの取り外しを確保し、Stripe 応答後に確定する。 */
@Service
@RequiredArgsConstructor
public class SavedCardDetachTransactions {

    private static final Duration LEASE_DURATION = Duration.ofMinutes(5);

    private final SavedCardRepository cards;
    private final NotificationCreditCustomerService customers;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Claim> claim(UUID cardId, Instant now) {
        Instant leaseUntil = now.plus(LEASE_DURATION).truncatedTo(ChronoUnit.MICROS);
        return cards.lockForDetach(cardId)
                .filter(card -> card.claimDetach(now, leaseUntil))
                .map(card -> new Claim(cardId, card.getStripePaymentMethodId(),
                        customers.findExisting(card.getOrganizationId()).orElse(null), leaseUntil));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(Claim claim, Instant now) {
        cards.lockForDetach(claim.cardId())
                .ifPresent(card -> card.completeDetach(claim.leaseUntil(), now));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revokeExpiredRegistration(UUID cardId, Instant now) {
        cards.lockForDetach(cardId).filter(card -> card.getState() == State.REGISTERING)
                .ifPresent(card -> card.revoke(now, null, RevocationReason.REGISTRATION_EXPIRED));
    }

    public record Claim(UUID cardId, String stripePaymentMethodId, String stripeCustomerId, Instant leaseUntil) {}
}
