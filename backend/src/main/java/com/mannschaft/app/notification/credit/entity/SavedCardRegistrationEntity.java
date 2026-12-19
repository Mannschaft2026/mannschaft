package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.Instant;
import java.util.UUID;

/** カード登録の同意・操作者と Stripe SetupIntent の対応。カード情報と秘密値は保存しない。 */
@Entity
@Table(name = "notification_credit_card_registrations")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SavedCardRegistrationEntity extends UuidV7Entity {
    @Column(nullable = false) private Long organizationId;
    @Column(nullable = false) private Long actorId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private SavedCardLifecycle.Ownership ownership;
    @Column(nullable = false, length = 100) private String consentVersion;
    @Convert(converter = StripeReferenceBytesConverter.class)
    @Column(nullable = false, length = 200, columnDefinition = "VARBINARY(200)")
    private String stripeCustomerId;
    @Convert(converter = StripeReferenceBytesConverter.class)
    @Column(length = 200, unique = true, columnDefinition = "VARBINARY(200)")
    private String stripeSetupId;
    private UUID savedCardId;
    @Column(nullable = false) private Instant expiresAt;
    @Column(nullable = false) private boolean cancelled;

    public static SavedCardRegistrationEntity start(Long organizationId, Long actorId, SavedCardLifecycle.Ownership ownership,
                                                    String consentVersion, String stripeCustomerId, Instant expiresAt) {
        var registration = new SavedCardRegistrationEntity();
        registration.organizationId = organizationId;
        registration.actorId = actorId;
        registration.ownership = ownership;
        registration.consentVersion = consentVersion;
        registration.stripeCustomerId = stripeCustomerId;
        registration.expiresAt = expiresAt;
        return registration;
    }

    public void recordSetup(String setupId) {
        stripeSetupId = setupId;
    }

    public void reserveCard(UUID savedCardId) {
        this.savedCardId = savedCardId;
    }
}
