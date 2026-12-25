package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** 承認・見積・本人・Stripe のオブジェクトを永続的に結ぶ WIP の試行。 */
@Entity
@Table(name = "billing_checkout_approval_attempts", uniqueConstraints = {
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_quote_id", columnNames = "quote_id"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_approval_id", columnNames = "approval_id"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_contract_id", columnNames = "contract_id"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_stripe_session_ref", columnNames = "stripe_session_ref"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_stripe_initial_intent_ref", columnNames = "stripe_initial_intent_ref"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_stripe_initial_invoice_ref", columnNames = "stripe_initial_invoice_ref"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_stripe_schedule_ref", columnNames = "stripe_schedule_ref"),
        @UniqueConstraint(name = "uq_billing_checkout_approval_attempts_stripe_subscription_ref", columnNames = "stripe_subscription_ref")
})
@Getter
@SuperBuilder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class BillingCheckoutAttemptEntity extends UuidV7Entity {
    @Column(name = "quote_id", nullable = false, columnDefinition = "BINARY(16)") private UUID quoteId;
    @Column(name = "approval_id", nullable = false, columnDefinition = "BINARY(16)") private UUID approvalId;
    @Column(name = "contract_id", nullable = false, columnDefinition = "BINARY(16)") private UUID contractId;
    @Column(name = "actor_id", nullable = false) private Long actorId;
    @Column(name = "session_hash", nullable = false, length = 64) private String sessionHash;
    @Column(name = "quote_snapshot", nullable = false, columnDefinition = "JSON") private String quoteSnapshot;
    @Column(name = "stripe_customer_ref", nullable = false, length = 255) private String stripeCustomerRef;
    @Column(name = "stripe_price_ref", nullable = false, length = 255) private String stripePriceRef;
    @Column(name = "initial_amount", nullable = false) private Long initialAmount;
    @Column(name = "monthly_amount", nullable = false) private Long monthlyAmount;
    @Column(name = "currency", nullable = false, length = 3) private String currency;
    @Column(name = "next_start_at", nullable = false) private Instant nextStartAt;
    @Column(name = "stripe_session_ref", length = 255) private String stripeSessionRef;
    @Column(name = "stripe_initial_intent_ref", length = 255) private String stripeInitialIntentRef;
    @Column(name = "stripe_initial_invoice_ref", length = 255) private String stripeInitialInvoiceRef;
    @Column(name = "stripe_payment_method_ref", length = 255) private String stripePaymentMethodRef;
    @Column(name = "stripe_schedule_ref", length = 255) private String stripeScheduleRef;
    @Column(name = "stripe_subscription_ref", length = 255) private String stripeSubscriptionRef;
    @Column(name = "verified_checkout_event_ref", length = 255) private String verifiedCheckoutEventRef;
    @Column(name = "stripe_livemode") private Boolean stripeLivemode;
    @Column(name = "return_success_nonce", length = 36) private String returnSuccessNonce;
    @Column(name = "return_cancel_nonce", length = 36) private String returnCancelNonce;
    @Column(name = "return_signing_key_id", length = 128) private String returnSigningKeyId;
    @Column(name = "return_base_url", length = 1024) private String returnBaseUrl;
    @Column(name = "return_issued_at") private Instant returnIssuedAt;
    @Column(name = "return_expires_at") private Instant returnExpiresAt;
    @Enumerated(EnumType.STRING) @Column(name = "status", nullable = false, length = 32)
    private BillingCheckoutAttemptStatus status;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Version @Column(name = "version", nullable = false) private Long version;

    void initializeReturnState(String successNonce, String cancelNonce, String keyId, String baseUrl, Instant issuedAt, Instant expiresAt) {
        if (returnSigningKeyId != null || returnSuccessNonce != null || returnCancelNonce != null
                || returnBaseUrl != null || returnIssuedAt != null || returnExpiresAt != null) throw new IllegalStateException("return state already initialized");
        returnSuccessNonce = successNonce;
        returnCancelNonce = cancelNonce;
        returnSigningKeyId = keyId;
        returnBaseUrl = baseUrl;
        returnIssuedAt = issuedAt;
        returnExpiresAt = expiresAt;
    }

    void attachSession(String sessionRef, Instant now) {
        if (status == BillingCheckoutAttemptStatus.CHECKOUT_READY && sessionRef.equals(stripeSessionRef)) return;
        if (status != BillingCheckoutAttemptStatus.RESERVED || stripeSessionRef != null) throw new IllegalStateException("Checkout 試行の状態が一致しません");
        stripeSessionRef = sessionRef;
        status = BillingCheckoutAttemptStatus.CHECKOUT_READY;
        updatedAt = now;
    }

    void recordInitial(String eventRef, String intentRef, String invoiceRef, String paymentMethodRef, boolean livemode, Instant now) {
        if ((status == BillingCheckoutAttemptStatus.INITIAL_VERIFIED
                || status == BillingCheckoutAttemptStatus.SCHEDULE_CREATING
                || status == BillingCheckoutAttemptStatus.SCHEDULED
                || status == BillingCheckoutAttemptStatus.ACTIVE)
                && intentRef.equals(stripeInitialIntentRef) && java.util.Objects.equals(invoiceRef, stripeInitialInvoiceRef)
                && paymentMethodRef.equals(stripePaymentMethodRef) && java.util.Objects.equals(stripeLivemode, livemode)) return;
        if (status != BillingCheckoutAttemptStatus.CHECKOUT_READY) throw new IllegalStateException("初回決済の状態が一致しません");
        verifiedCheckoutEventRef = eventRef;
        stripeLivemode = livemode;
        stripeInitialIntentRef = intentRef;
        stripeInitialInvoiceRef = invoiceRef;
        stripePaymentMethodRef = paymentMethodRef;
        status = BillingCheckoutAttemptStatus.INITIAL_VERIFIED;
        updatedAt = now;
    }

    void markScheduleCreating(Instant now) {
        if (status == BillingCheckoutAttemptStatus.SCHEDULE_CREATING) return;
        if (status != BillingCheckoutAttemptStatus.INITIAL_VERIFIED) throw new IllegalStateException("継続予約の状態が一致しません");
        status = BillingCheckoutAttemptStatus.SCHEDULE_CREATING;
        updatedAt = now;
    }

    void attachSchedule(String scheduleRef, Instant now) {
        if (status == BillingCheckoutAttemptStatus.SCHEDULED && scheduleRef.equals(stripeScheduleRef)) return;
        if (status != BillingCheckoutAttemptStatus.SCHEDULE_CREATING || stripeScheduleRef != null) throw new IllegalStateException("継続予約の状態が一致しません");
        stripeScheduleRef = scheduleRef;
        status = BillingCheckoutAttemptStatus.SCHEDULED;
        updatedAt = now;
    }

    void markActive(Instant now) {
        if (status == BillingCheckoutAttemptStatus.ACTIVE) return;
        if (status != BillingCheckoutAttemptStatus.SCHEDULED || stripeScheduleRef == null) throw new IllegalStateException("Schedule 未確定です");
        status = BillingCheckoutAttemptStatus.ACTIVE;
        updatedAt = now;
    }

    void attachSubscription(String subscriptionRef, Instant now) {
        if (stripeSubscriptionRef != null) {
            if (!stripeSubscriptionRef.equals(subscriptionRef)) throw new IllegalStateException("Subscription が一致しません");
            return;
        }
        if (status != BillingCheckoutAttemptStatus.ACTIVE || subscriptionRef == null || subscriptionRef.isBlank()) {
            throw new IllegalStateException("Subscription を紐付けできません");
        }
        stripeSubscriptionRef = subscriptionRef;
        updatedAt = now;
    }
}
