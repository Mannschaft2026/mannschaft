package com.mannschaft.app.billing;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 引継ぎ専用カード登録の試行。カード番号とStripeクライアントシークレットは保存しない。 */
@Entity
@Table(name = "billing_handover_card_setups")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class BillingHandoverCardSetupEntity extends UuidV7Entity {
    @Column(name = "approval_id", columnDefinition = "BINARY(16)", nullable = false, unique = true, updatable = false)
    private UUID approvalId;
    @Column(name = "handover_id", columnDefinition = "BINARY(16)", nullable = false)
    private UUID handoverId;
    @Column(name = "user_id", nullable = false)
    private Long userId;
    @Column(name = "session_hash", nullable = false, columnDefinition = "CHAR(64)")
    private String sessionHash;
    @Column(name = "stripe_customer_id", length = 100)
    private String stripeCustomerId;
    @Column(name = "setup_intent_id", length = 100)
    private String setupIntentId;
    @Column(name = "payment_method_id", length = 100)
    private String paymentMethodId;
    @Column(name = "brand", length = 32)
    private String brand;
    @Column(name = "last4", columnDefinition = "CHAR(4)")
    private String last4;
    @Column(name = "confirmed_at")
    private Instant confirmedAt;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    BillingHandoverCardSetupEntity(UUID approvalId, UUID handoverId, Long userId, String sessionHash, Instant expiresAt) {
        this.approvalId = approvalId;
        this.handoverId = handoverId;
        this.userId = userId;
        this.sessionHash = sessionHash;
        this.expiresAt = expiresAt;
    }

    void recordStripeSetup(String customerId, String intentId) {
        stripeCustomerId = customerId;
        setupIntentId = intentId;
    }

    void confirm(String methodId, String cardBrand, String cardLast4, Instant now) {
        paymentMethodId = methodId;
        brand = cardBrand;
        last4 = cardLast4;
        confirmedAt = now;
    }
}
