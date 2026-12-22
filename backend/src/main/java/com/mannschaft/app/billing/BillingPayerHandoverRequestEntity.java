package com.mannschaft.app.billing;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

import java.time.Instant;
import java.util.UUID;

/**
 * 柱③-B 組織契約の請求担当引継（CMP-260901-1538・V203）: {@code billing_payer_handover_requests}。
 *
 * <p>{@code billing_contracts} の payer（請求担当）引継要求を管理する。クロスドメイン FK 禁止方針
 * （{@code docs/architecture/domain_db_design_principles.md} 原則1）に従い、{@code old_payer_user_id}/
 * {@code new_payer_user_id} は auth ドメインへの直接 FK を張らずインデックスのみで論理参照する。</p>
 *
 * <p>新規テーブルのため {@link UuidV7Entity}（UUIDv7 主キー）を継承する（CLAUDE.md 原則6）。
 * {@code deleted_at} を持たない append-only 履歴（終端状態は {@code open_old_contract_id} 生成列で
 * NULL 化され UNIQUE から除外される）ため {@code AbstractTenantAwareRepository} は継承しない
 * （{@link ActiveContractPointerEntity} と同型の判断・設計書 §4.2）。</p>
 *
 * <p>{@code open_old_contract_id}（生成列・DB側で自動計算）は JPA では書き込み対象にならないため
 * このエンティティにはマッピングしない（DDL 側のみで UNIQUE 制約を担保する）。</p>
 *
 * <p>設計書: {@code docs/architecture/billing_payer_handover_design.md} §4.2</p>
 */
@Entity
@Table(name = "billing_payer_handover_requests", uniqueConstraints =
        @UniqueConstraint(name = "uk_handover_checkout_approval", columnNames = "checkout_approval_id"))
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
@EqualsAndHashCode(callSuper = true)
public class BillingPayerHandoverRequestEntity extends UuidV7Entity {

    /** 引継元 {@code billing_contracts.id}。 */
    @Column(name = "old_contract_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID oldContractId;

    /** 引継先 {@code billing_contracts.id}（ACCEPTED 以降で確定・PENDING_HANDOVER 状態で作成）。 */
    @Column(name = "new_contract_id", columnDefinition = "BINARY(16)")
    private UUID newContractId;

    /** TEAM または ORG のみ許容（USER は引継対象外・アプリ層で拒否）。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "scope_kind", nullable = false, length = 8)
    private EntitlementScopeKind scopeKind;

    @Column(name = "scope_id", nullable = false)
    private Long scopeId;

    /** 退会予定・引継元の payer。 */
    @Column(name = "old_payer_user_id", nullable = false)
    private Long oldPayerUserId;

    /** 承諾した引継先 ADMIN（ACCEPTED 以降で確定）。 */
    @Column(name = "new_payer_user_id")
    private Long newPayerUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private PayerHandoverStatus status;

    /**
     * 要求が発行された瞬間。世界のどこで見ても同じ1点であるため
     * {@code docs/architecture/datetime_policy_utc_instant_vs_wallclock.md} 方針3点目に従い
     * {@link Instant} で持つ（Codex検分・DateTimeAndZoneGuardTest対応。以下同ファイル内の
     * 全 {@link Instant} フィールドも同じ理由）。
     */
    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt;

    /** 既定 requested_at + 14日。期限内未引継は期末解約へフォールバック（設計書 §5.4）。 */
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "accepted_at")
    private Instant acceptedAt;

    @Column(name = "checkout_approval_id", columnDefinition = "BINARY(16)")
    private UUID checkoutApprovalId;

    @Column(name = "checkout_approval_session", length = 128)
    private String checkoutApprovalSession;

    @Column(name = "checkout_approval_terms_hash", columnDefinition = "CHAR(64)")
    private String checkoutApprovalTermsHash;

    @Column(name = "checkout_first_reserved_at")
    private Instant checkoutFirstReservedAt;

    /** 契約専用 Customer で現在実行または照合する初回請求の承認。 */
    @Column(name = "first_payment_approval_id", columnDefinition = "BINARY(16)")
    private UUID firstPaymentApprovalId;

    /** 初回請求の確定不成立を最初に記録した時刻。再承認でも通知を重複させない。 */
    @Column(name = "first_payment_declined_at")
    private Instant firstPaymentDeclinedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** P0-2: 新サブスク作成成功時点で永続化する一次防衛の要。 */
    @Column(name = "psp_new_subscription_ref", length = 64)
    private String pspNewSubscriptionRef;

    /**
     * R4-P1-2: 旧サブスクへの {@code cancel_at_period_end=true} 設定 API が成功した時点で永続化。
     * NULLのままACCEPTED以降に残る行は設定が未完了/未確認であることを示し、夜次照合バッチの検出対象になる。
     */
    @Column(name = "old_cancel_scheduled_at")
    private Instant oldCancelScheduledAt;

    /**
     * PR-4（Codex 検分3巡目 P1-3）: 新サブスクの {@code pending_setup_intent} が
     * <b>解決済みであることを確認した</b>時刻（V205）。
     *
     * <p>{@code SWITCHING} 滞留の夜次照合はこの列が NULL の行だけを対象にする。
     * 認証が完了して旧期末を待っているだけの<b>正常な行</b>は処理しても状態が変わらないため、
     * 除外しないと毎晩の抽出に残り続け、1回の実行件数の上限を埋めて
     * <b>後続の認証未解決行を永久に飢餓させる</b>。{@code pending_setup_intent} は
     * 一度解決すると再び現れないため、この記録は後から覆らない。</p>
     */
    @Column(name = "setup_intent_verified_at")
    private Instant setupIntentVerifiedAt;

    /**
     * PR-4（Codex 検分5巡目 P1-2）: 失敗確定の後始末で旧サブスクの
     * {@code cancel_at_period_end} を差し戻すか（V207）。
     *
     * <p>{@code RESUME→FAILED} では運用者が明示的に選ぶ。夜次バッチが後始末を再試行するとき、
     * この判断を読まずに既定で動くと<b>運用者が「戻さない」と決めた旧契約を継続へ戻して</b>しまう。
     * {@code null} は既定（差し戻す）。</p>
     */
    @Column(name = "cleanup_revert_old_cancel")
    private Boolean cleanupRevertOldCancel;

    /**
     * PR-4（同上）: 失敗確定後に AC-20 の再要求・再通知を行うか（V207）。
     *
     * <p>{@code RESUME→FAILED} は「引継自体を諦める」という運用者の判断なので {@code false}。
     * {@code null} は既定（再通知する）。</p>
     */
    @Column(name = "cleanup_renotify")
    private Boolean cleanupRenotify;

    @Column(name = "cleanup_revert_approval_id")
    private UUID cleanupRevertApprovalId;

    @Column(name = "cleanup_revert_subscription_ref", length = 255)
    private String cleanupRevertSubscriptionRef;

    @Column(name = "cleanup_revert_customer_ref", length = 255)
    private String cleanupRevertCustomerRef;

    @Column(name = "cleanup_revert_quote_hash", length = 64)
    private String cleanupRevertQuoteHash;

    /** NULL は移行前の承認で、旧契約の撤回を未送信とみなさない。 */
    @Column(name = "cleanup_revert_dispatched")
    private Boolean cleanupRevertDispatched;

    /** 承認した世代の操作者。移行前の行では推定せず NULL のまま扱う。 */
    @Column(name = "cleanup_revert_approver_user_id")
    private Long cleanupRevertApproverUserId;

    @Column(name = "cleanup_revert_reapproval_required")
    private Boolean cleanupRevertReapprovalRequired;

    @Column(name = "cleanup_revert_next_charge_at")
    private Instant cleanupRevertNextChargeAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.updatedAt == null) {
            this.updatedAt = now;
        }
        if (this.status == null) {
            this.status = PayerHandoverStatus.REQUESTED;
        }
        if (this.requestedAt == null) {
            this.requestedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
