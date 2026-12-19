package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 本人確認を経てStripeに発行したカード登録の控え。カード番号やclientSecretは持たない。 */
@Entity
@Table(name = "membership_card_setups")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MembershipCardSetupEntity {
    @Id
    private UUID approvalId;
    @Column(nullable = false, length = 100)
    private String setupIntentId;
    @Column(nullable = false)
    private Long userId;
    @Column(nullable = false, length = 64)
    private String sessionHash;
    @Column(nullable = false, length = 100)
    private String stripeCustomerId;
    @Column(length = 64)
    private String previousPaymentMethodId;
    @Column(length = 64)
    private String confirmedPaymentMethodId;
    @Column(nullable = false)
    private Instant expiresAt;

    public MembershipCardSetupEntity(UUID approvalId, String setupIntentId, Long userId, String sessionHash,
                                     String stripeCustomerId, String previousPaymentMethodId, Instant expiresAt) {
        this.approvalId = approvalId;
        this.setupIntentId = setupIntentId;
        this.userId = userId;
        this.sessionHash = sessionHash;
        this.stripeCustomerId = stripeCustomerId;
        this.previousPaymentMethodId = previousPaymentMethodId;
        this.expiresAt = expiresAt;
    }

    public void recordConfirmedMethod(String paymentMethodId) {
        confirmedPaymentMethodId = paymentMethodId;
    }
}
