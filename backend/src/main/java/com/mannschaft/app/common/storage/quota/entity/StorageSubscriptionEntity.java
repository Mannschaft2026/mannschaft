package com.mannschaft.app.common.storage.quota.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * F13 スコープ別ストレージサブスクリプション（{@code storage_subscriptions}）。
 *
 * <p>各スコープ（組織・チーム・個人）が現在契約しているプランと使用量をリアルタイムで管理する。
 * {@code (scope_type, scope_id)} の組合せで一意。</p>
 *
 * <p>一意制約 {@code uq_ss_scope} は本番では V9.070 の DDL が作る。Entity にも宣言しているのは、Entity から
 * スキーマを作る結合試験（{@code ddl-auto: create}）にも同じ制約を張り、初回作成の競合
 * （{@code INSERT … ON DUPLICATE KEY UPDATE}）を本番と同じ条件で試すため（CMP-261217-0206 S-2）。</p>
 */
@Entity
@Table(name = "storage_subscriptions",
        uniqueConstraints = @UniqueConstraint(name = "uq_ss_scope", columnNames = {"scope_type", "scope_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@SuperBuilder(toBuilder = true)
public class StorageSubscriptionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** ORGANIZATION / TEAM / PERSONAL */
    @Column(name = "scope_type", nullable = false, length = 20)
    private String scopeType;

    @Column(name = "scope_id", nullable = false)
    private Long scopeId;

    @Column(name = "plan_id", nullable = false)
    private Long planId;

    @Column(name = "used_bytes", nullable = false)
    private Long usedBytes;

    @Column(name = "file_count", nullable = false)
    private Integer fileCount;

    @Column(name = "last_notified_threshold")
    private Short lastNotifiedThreshold;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
        if (this.usedBytes == null) {
            this.usedBytes = 0L;
        }
        if (this.fileCount == null) {
            this.fileCount = 0;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    /**
     * 使用量の変動を反映する（{@code delta} は正で増加・負で減少）。
     *
     * <p>減算は使用量・件数とも 0 を下回らないように丸める。正の加算が {@code long}（件数は {@code int}）を
     * あふれる場合は {@link ArithmeticException} で止め、値を変えない（CMP-261217-0206 S-3。あふれて負になった値を
     * 0 に丸めると、既存の使用量まで消えてしまうため）。</p>
     *
     * @throws ArithmeticException 正の加算があふれたとき
     */
    public void applyDelta(long deltaBytes, int deltaCount) {
        long nextBytes = deltaBytes > 0
                ? Math.addExact(this.usedBytes, deltaBytes)
                : Math.max(0L, this.usedBytes + deltaBytes);
        int nextCount = deltaCount > 0
                ? Math.addExact(this.fileCount, deltaCount)
                : Math.max(0, this.fileCount + deltaCount);
        this.usedBytes = nextBytes;
        this.fileCount = nextCount;
    }
}
