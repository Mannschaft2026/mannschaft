package com.mannschaft.app.billing;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

import java.time.Instant;

/**
 * F20.1 の不変な価格カタログ revision。
 *
 * <p>金額・税額・Stripe Price は子 {@link BillingPriceBandVersionEntity} のみが持つ。
 * {@code lockVersion} は Provision / activate 時の CAS 専用であり、revision 番号とは別物である。</p>
 */
@Entity
@Table(name = "billing_price_versions",
        // V196 の uk_bpv_identity / uk_bpv_revision_no / uk_bpv_catalog_revision と同一。
        // test profile は ddl-auto=create で Entity から schema を作るため、ここに書かないと
        // テストの schema にだけ UNIQUE が無い状態になる（uk_bcc_invoice と同型の宣言漏れ）。
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_bpv_identity",
                        columnNames = {"id", "product_kind", "product_key", "scope_kind"}),
                @UniqueConstraint(name = "uk_bpv_revision_no",
                        columnNames = {"product_kind", "product_key", "scope_kind", "revision_no"}),
                @UniqueConstraint(name = "uk_bpv_catalog_revision",
                        columnNames = {"product_kind", "product_key", "scope_kind", "catalog_revision"}),
                @UniqueConstraint(name = "uk_bpv_single_future",
                        columnNames = {"future_reservation_key"}),
                @UniqueConstraint(name = "uk_bpv_future_start",
                        columnNames = {"product_kind", "product_key", "scope_kind", "future_start_key"})
        })
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
@EqualsAndHashCode(callSuper = true)
public class BillingPriceVersionEntity extends UuidV7Entity {

    @Enumerated(EnumType.STRING)
    @Column(name = "product_kind", nullable = false, length = 8)
    private BillingProductKind productKind;

    @Column(name = "product_key", nullable = false, length = 64)
    private String productKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "scope_kind", nullable = false, length = 8)
    private EntitlementScopeKind scopeKind;

    @Column(name = "organization_id")
    private Long organizationId;

    @Column(name = "catalog_revision", nullable = false, length = 64)
    private String catalogRevision;

    @Column(name = "revision_no", nullable = false)
    private Long revisionNo;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private BillingPriceVersionStatus status;

    @Column(name = "provision_attempts", nullable = false)
    private Integer provisionAttempts;

    /** PROVISIONING の現世代が最後に生存を確認した時刻。旧版の行は null。 */
    @Column(name = "provision_heartbeat_at", columnDefinition = "DATETIME(6)")
    private Instant provisionHeartbeatAt;

    @Column(name = "last_provision_error_code", length = 64)
    private String lastProvisionErrorCode;

    @Column(name = "effective_from", nullable = false)
    private Instant effectiveFrom;

    @Column(name = "effective_until")
    private Instant effectiveUntil;

    /** 旧アプリの行は既定値 false のまま単一予約制約に従う。 */
    @Column(name = "multiple_future_allowed", nullable = false, columnDefinition = "BOOLEAN DEFAULT FALSE")
    private boolean multipleFutureAllowed;

    @Column(name = "future_reservation_key", insertable = false, updatable = false,
            columnDefinition = "VARCHAR(200) GENERATED ALWAYS AS "
                    + "(CASE WHEN multiple_future_allowed = FALSE "
                    + "AND status IN ('DRAFT','PROVISIONING','PROVISION_FAILED','READY','SCHEDULED') "
                    + "THEN CONCAT(product_kind, '|', product_key, '|', scope_kind) ELSE NULL END) STORED")
    private String futureReservationKey;

    /** 同一開始日時の未確定・予約済み版は、ローリング配備中も1本まで。 */
    @Column(name = "future_start_key", insertable = false, updatable = false,
            columnDefinition = "DATETIME(6) GENERATED ALWAYS AS "
                    + "(CASE WHEN status IN ('DRAFT','PROVISIONING','PROVISION_FAILED','READY','SCHEDULED') "
                    + "THEN effective_from ELSE NULL END) STORED")
    private Instant futureStartKey;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * 試練隊（第2陣）出陣時の申し送り: {@code @Builder.Default} が無いと、テストがビルダー経由で
     * 作った Entity の {@code lockVersion} が null のままとなり、E群/F群/G群の CAS 系試練が
     * 「{@code revision.getLockVersion() + 1}」等の unboxing で {@link NullPointerException} を
     * 送出して意図した {@code BusinessException} の検証を隠してしまう（永続化前の Hibernate 既定値 0 を
     * ビルダーにも反映する）。
     */
    @Version
    @Builder.Default
    @Column(name = "lock_version", nullable = false)
    private Long lockVersion = 0L;

    @Column(name = "created_by")
    private Long createdBy;

    @Enumerated(EnumType.STRING)
    @Column(name = "creation_source", nullable = false, length = 24)
    private BillingPriceCreationSource creationSource;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
        if (status == null) {
            status = BillingPriceVersionStatus.DRAFT;
        }
        if (provisionAttempts == null) {
            provisionAttempts = 0;
        }
    }

    @jakarta.persistence.PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }
}
