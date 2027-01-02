package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 本人確認を経てStripeに発行したカード登録の控え。カード番号やclientSecretは持たない。 */
@Entity
@Table(name = "membership_card_setups")
@AttributeOverride(name = "id", column = @Column(name = "approval_id", columnDefinition = "BINARY(16)"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MembershipCardSetupEntity extends UuidV7Entity {
    @Column(length = 100)
    private String setupIntentId;
    @Column(nullable = false)
    private Long userId;
    @Column(nullable = false, length = 64)
    private String sessionHash;
    @Column(length = 100)
    private String requestedCustomerId;
    @Column(length = 100)
    private String stripeCustomerId;
    private Long customerRecordId;
    @Column(length = 64)
    private String previousPaymentMethodId;
    @Column(length = 64)
    private String confirmedPaymentMethodId;
    @Column(nullable = false)
    private Instant expiresAt;

    public MembershipCardSetupEntity(UUID approvalId, Long userId, String sessionHash, String requestedCustomerId,
                                     String previousPaymentMethodId, Instant expiresAt) {
        setId(approvalId);
        this.userId = userId;
        this.sessionHash = sessionHash;
        this.requestedCustomerId = requestedCustomerId;
        this.previousPaymentMethodId = previousPaymentMethodId;
        this.expiresAt = expiresAt;
    }

    public void recordSetup(StripeCustomerEntity customer, String setupIntentId) {
        this.stripeCustomerId = customer.getStripeCustomerId();
        this.customerRecordId = customer.getId();
        this.setupIntentId = setupIntentId;
    }

    public void recordConfirmedMethod(String paymentMethodId) {
        confirmedPaymentMethodId = paymentMethodId;
    }

    public UUID getApprovalId() {
        return getId();
    }
}
