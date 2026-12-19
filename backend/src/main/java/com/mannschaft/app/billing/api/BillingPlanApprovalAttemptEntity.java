package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** 承認と変更試行の一意な対応。認証トークン本体は保存しない。 */
@Entity
@Table(name = "billing_plan_approval_attempts", uniqueConstraints = {
        @UniqueConstraint(name = "uk_bpa_approval", columnNames = "approval_id"),
        @UniqueConstraint(name = "uk_bpa_preview", columnNames = "preview_id"),
        @UniqueConstraint(name = "uk_bpa_change", columnNames = "change_id")})
@Getter
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
class BillingPlanApprovalAttemptEntity extends UuidV7Entity {
    @Column(name = "approval_id", nullable = false, columnDefinition = "BINARY(16)") private UUID approvalId;
    @Column(name = "preview_id", nullable = false, columnDefinition = "BINARY(16)") private UUID previewId;
    @Column(name = "contract_id", nullable = false, columnDefinition = "BINARY(16)") private UUID contractId;
    @Column(name = "change_id", nullable = false, columnDefinition = "BINARY(16)") private UUID changeId;
    @Column(name = "billing_customer_id", nullable = false, columnDefinition = "BINARY(16)") private UUID billingCustomerId;
    @Column(name = "stripe_customer_ref", nullable = false, length = 255) private String stripeCustomerRef;
    @Column(name = "payment_method_ref", nullable = false, length = 255) private String paymentMethodRef;
    @Column(name = "payment_intent_ref", length = 255) private String paymentIntentRef;
    /** 旧行は NULL。新規予約は承認した取引内容を保存する。 */
    @Column(name = "approved_details_json", columnDefinition = "JSON") private String approvedDetailsJson;
    @Column(name = "actor_id", nullable = false) private Long actorId;
    @Column(name = "session_hash", nullable = false, length = 64) private String sessionHash;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
}
