package com.mannschaft.app.notification.credit.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.Instant;
import java.util.Objects;

/** 通知クレジット専用カードの状態。認可は呼び出し側で行う。 */
@Entity
@Table(name = "notification_credit_saved_cards")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SavedCardEntity extends UuidV7Entity {
    @Column(nullable = false) private Long organizationId;
    @Column(nullable = false) private Long registeredByUserId;
    @Convert(converter = StripeReferenceBytesConverter.class)
    @Column(nullable = false, length = 200, unique = true, columnDefinition = "VARBINARY(200)")
    private String stripePaymentMethodId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private SavedCardLifecycle.Ownership ownership;
    private Long ownerId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private SavedCardLifecycle.State state;
    @Enumerated(EnumType.STRING) @Column(length = 20) private SavedCardLifecycle.Evidence evidence;
    private Boolean delegated;
    private Long confirmedByUserId;
    @Column(columnDefinition = "DATETIME(6)") private Instant confirmedAt;
    @Column(length = 100) private String consentVersion;
    @Column(length = 100) private String registrationConsentVersion;
    @Column(columnDefinition = "DATETIME(6)") private Instant revokedAt;
    private Long revokedByUserId;
    @Enumerated(EnumType.STRING) @Column(length = 40) private SavedCardLifecycle.RevocationReason revocationReason;
    @Column(columnDefinition = "DATETIME(6)") private Instant nextDetachAt;
    @Column(columnDefinition = "DATETIME(6)") private Instant detachedAt;
    @Version private long version;
    @CreationTimestamp @Column(nullable = false, updatable = false, columnDefinition = "DATETIME(6)") private Instant createdAt;
    @UpdateTimestamp @Column(nullable = false, columnDefinition = "DATETIME(6)") private Instant updatedAt;

    public static SavedCardEntity organization(Long organizationId, Long registeredByUserId, String paymentMethodId) {
        return create(organizationId, registeredByUserId, paymentMethodId, SavedCardLifecycle.organization());
    }

    public static SavedCardEntity managedBy(Long organizationId, Long registeredByUserId, String paymentMethodId, Long ownerId) {
        return create(organizationId, registeredByUserId, paymentMethodId, SavedCardLifecycle.managedBy(ownerId));
    }

    public static SavedCardEntity registering(Long organizationId, Long registeredByUserId, String paymentMethodId,
                                              SavedCardLifecycle.Ownership ownership, String consentVersion) {
        Long ownerId = ownership == SavedCardLifecycle.Ownership.MANAGER ? registeredByUserId : null;
        var card = create(organizationId, registeredByUserId, paymentMethodId,
                SavedCardLifecycle.registering(ownership, ownerId));
        card.registrationConsentVersion = consentVersion;
        return card;
    }

    public void finishRegistration() {
        var lifecycle = lifecycle();
        lifecycle.finishRegistration();
        state = lifecycle.state();
    }

    private static SavedCardEntity create(Long organizationId, Long registeredByUserId, String paymentMethodId, SavedCardLifecycle lifecycle) {
        if (organizationId == null || organizationId <= 0 || registeredByUserId == null || registeredByUserId <= 0
                || paymentMethodId == null || paymentMethodId.isBlank() || paymentMethodId.length() > 200) {
            throw new IllegalArgumentException("組織、登録者と支払手段が必要です");
        }
        var card = new SavedCardEntity();
        card.organizationId = organizationId;
        card.registeredByUserId = registeredByUserId;
        card.stripePaymentMethodId = paymentMethodId;
        card.ownership = lifecycle.ownership();
        card.ownerId = lifecycle.ownerId();
        card.state = lifecycle.state();
        return card;
    }

    public void confirm(SavedCardLifecycle.Evidence evidence, boolean delegated, Long actorId, Instant at, String consentVersion) {
        if (actorId == null || actorId <= 0 || at == null || consentVersion == null || consentVersion.isBlank() || consentVersion.length() > 100) {
            throw new IllegalArgumentException("確認者、日時と同意文の版が必要です");
        }
        var lifecycle = lifecycle();
        lifecycle.confirm(evidence, delegated);
        this.evidence = evidence;
        this.delegated = delegated;
        this.confirmedByUserId = actorId;
        this.confirmedAt = at;
        this.consentVersion = consentVersion;
        this.state = lifecycle.state();
    }

    /** 利用停止と Stripe 取り外しの予約を、同じトランザクションで確定する。 */
    public void revoke(Instant now) {
        revoke(now, null, SavedCardLifecycle.RevocationReason.REMOVED);
    }

    public void revokeByAdmin(Instant now, Long actorId) {
        var reason = ownership == SavedCardLifecycle.Ownership.ORGANIZATION && state == SavedCardLifecycle.State.CONFIRMED
                ? SavedCardLifecycle.RevocationReason.ORGANIZATION_CONFIRMATION_REVOKED
                : SavedCardLifecycle.RevocationReason.REMOVED;
        revoke(now, actorId, reason);
    }

    public void revoke(Instant now, Long actorId, SavedCardLifecycle.RevocationReason reason) {
        if (state == SavedCardLifecycle.State.REVOKED) {
            return;
        }
        revokedAt = Objects.requireNonNull(now);
        revokedByUserId = actorId;
        revocationReason = Objects.requireNonNull(reason);
        // タイムアウトした Stripe attach が遅れて確定する場合に備え、取り外しは猶予後に照合する。
        nextDetachAt = state == SavedCardLifecycle.State.REGISTERING ? now.plusSeconds(60) : now;
        var lifecycle = lifecycle();
        lifecycle.revoke();
        state = lifecycle.state();
    }

    public boolean claimDetach(Instant now, Instant leaseUntil) {
        if (state != SavedCardLifecycle.State.REVOKED || nextDetachAt == null || nextDetachAt.isAfter(now)) {
            return false;
        }
        nextDetachAt = leaseUntil;
        return true;
    }

    public void completeDetach(Instant leaseUntil, Instant now) {
        if (leaseUntil.equals(nextDetachAt)) {
            detachedAt = now;
            nextDetachAt = null;
        }
    }

    public boolean isUsable() { return lifecycle().isUsable(); }

    private SavedCardLifecycle lifecycle() { return SavedCardLifecycle.restore(ownership, ownerId, state); }
}
