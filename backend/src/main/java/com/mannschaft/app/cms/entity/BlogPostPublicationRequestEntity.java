package com.mannschaft.app.cms.entity;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

/**
 * 個人ブログ記事の掲載申請（CMP-261207-0834。仕様 F06.1 {@code blog_post_publication_requests}）。
 *
 * <p>申請時のスナップショット（題名・本文・要約・カバー画像）を持ち、審査はスナップショットに対して行う
 * （申請後に作者が個人記事を直しても審査対象は変わらない）。掲載先は {@code team_id} と {@code organization_id} の
 * ちょうど一方（CHECK で XOR）。{@code applicant_id} は退会の確定（強匿名化）で NULL になる。</p>
 *
 * <p>一意キー・CHECK は migration（V301）と同じ名前でエンティティにも宣言する。テストのスキーマはエンティティから
 * 作る（{@code ddl-auto: create}）ため、宣言しないと並行申請で PENDING が 2 行できる。</p>
 *
 * <p>状態遷移の操作（承認・却下・取消・取り下げ）は遷移の可否を確かめない。呼び出し側（Service）が
 * {@code PublicationRequestTransitions#next} で遷移表を引いてから呼ぶ。強匿名化は Repository の一括 UPDATE で行う。</p>
 */
@Entity
@Table(name = "blog_post_publication_requests", uniqueConstraints = {
        @UniqueConstraint(name = "uq_bppr_pending_team",
                columnNames = {"source_post_id", "team_id", "pending_unique_key"}),
        @UniqueConstraint(name = "uq_bppr_pending_org",
                columnNames = {"source_post_id", "organization_id", "pending_unique_key"})
})
@Check(name = "chk_bppr_scope", constraints = "(team_id IS NULL) <> (organization_id IS NULL)")
@Check(name = "chk_bppr_status",
        constraints = "status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'WITHDRAWN')")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BlogPostPublicationRequestEntity extends UuidV7Entity {

    /** 掲載元の個人記事（{@code blog_posts.id}。同一ドメインの FK）。 */
    @Column(name = "source_post_id", nullable = false)
    private Long sourcePostId;

    /** 掲載先チーム（FK なし）。 */
    @Column(name = "team_id")
    private Long teamId;

    /** 掲載先組織（FK なし）。 */
    @Column(name = "organization_id")
    private Long organizationId;

    /** 申請者（掲載元の作者）。退会の強匿名化で NULL。 */
    @Column(name = "applicant_id")
    private Long applicantId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private PublicationRequestStatus status = PublicationRequestStatus.PENDING;

    /**
     * PENDING の行だけ 1、それ以外は NULL になる生成列。DB が算出し、Java からは書かない。
     * 「記事×掲載先で PENDING は 1 件」の一意キー {@code uq_bppr_pending_*} の一部。
     */
    @Column(name = "pending_unique_key", insertable = false, updatable = false,
            columnDefinition = "TINYINT GENERATED ALWAYS AS (IF(status = 'PENDING', 1, NULL)) VIRTUAL")
    private Integer pendingUniqueKey;

    @Column(name = "snapshot_title", nullable = false, length = 200)
    private String snapshotTitle;

    /** 申請時の本文。r2Key は個人スコープのまま（承認時に掲載先スコープのキーへ書き換えて写しへ入れる）。 */
    @Column(name = "snapshot_body", nullable = false, columnDefinition = "MEDIUMTEXT")
    private String snapshotBody;

    @Column(name = "snapshot_excerpt", length = 500)
    private String snapshotExcerpt;

    @Column(name = "snapshot_cover_image_url", length = 500)
    private String snapshotCoverImageUrl;

    /** 申請時の掲載元記事の version（参考値。審査の照合には使わない）。 */
    @Column(name = "source_post_version", nullable = false)
    private Integer sourcePostVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "requested_visibility", nullable = false, length = 30)
    private Visibility requestedVisibility;

    /** 承認者が決めた閲覧範囲（写しの visibility になる）。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "approved_visibility", length = 30)
    private Visibility approvedVisibility;

    /** 承認者が決めた掲載の予約日時（NULL = 承認と同時に掲載）。 */
    @Column(name = "scheduled_at")
    private Instant scheduledAt;

    /** 承認不要設定により自動承認された。 */
    @Column(name = "auto_approved", nullable = false)
    @Builder.Default
    private boolean autoApproved = false;

    /** 承認・却下・手動の取り下げをした者（自動承認・連動では NULL のまま／変えない）。 */
    @Column(name = "reviewer_id")
    private Long reviewerId;

    @Column(name = "reviewed_at")
    private Instant reviewedAt;

    @Column(name = "rejection_reason", length = 500)
    private String rejectionReason;

    /** 楽観的ロック。承認・却下の要求に必須で、不一致は 409 {@code CMS_009}。 */
    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Integer version = 1;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** 掲載先がチームか。 */
    public boolean targetsTeam() {
        return teamId != null;
    }

    /** 掲載先のスコープ ID（チームまたは組織）。 */
    public Long targetScopeId() {
        return teamId != null ? teamId : organizationId;
    }

    /**
     * スコープ管理者の承認（PENDING → APPROVED）。
     *
     * @param reviewer    承認した者
     * @param at          承認時刻
     * @param visibility  承認者が決めた閲覧範囲（写しの visibility）
     * @param scheduledAt 掲載の予約日時（NULL = 承認と同時に掲載）
     */
    public void approve(Long reviewer, Instant at, Visibility visibility, Instant scheduledAt) {
        this.status = PublicationRequestStatus.APPROVED;
        this.reviewerId = reviewer;
        this.reviewedAt = at;
        this.approvedVisibility = visibility;
        this.scheduledAt = scheduledAt;
    }

    /**
     * スコープ管理者の却下（PENDING → REJECTED）。
     *
     * @param reviewer 却下した者
     * @param at       却下時刻
     * @param reason   却下理由
     */
    public void reject(Long reviewer, Instant at, String reason) {
        this.status = PublicationRequestStatus.REJECTED;
        this.reviewerId = reviewer;
        this.reviewedAt = at;
        this.rejectionReason = reason;
    }

    /** 申請者の取消、または連動の取消（PENDING → CANCELLED）。審査者・審査時刻は変えない。 */
    public void cancel() {
        this.status = PublicationRequestStatus.CANCELLED;
    }

    /**
     * 手動の取り下げ（APPROVED → WITHDRAWN）。取り下げた者と時刻を記録する。
     *
     * @param actor 取り下げた者（スコープ管理者または作者）
     * @param at    取り下げ時刻
     */
    public void withdraw(Long actor, Instant at) {
        this.status = PublicationRequestStatus.WITHDRAWN;
        this.reviewerId = actor;
        this.reviewedAt = at;
    }

    /** 連動の取り下げ（APPROVED → WITHDRAWN）。システムの操作なので審査者・審査時刻は変えない。 */
    public void withdrawByCascade() {
        this.status = PublicationRequestStatus.WITHDRAWN;
    }
}
