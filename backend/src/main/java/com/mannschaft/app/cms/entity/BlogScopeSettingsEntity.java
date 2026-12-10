package com.mannschaft.app.cms.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

/**
 * チーム／組織ごとのブログ設定（CMP-261207-0833。掲載申請モデル PR-S。仕様 F06.1 {@code blog_scope_settings}）。
 *
 * <p>{@code team_id} と {@code organization_id} のちょうど一方を持つ（DB の CHECK で XOR を保証）。
 * 行が無いスコープは既定値（{@code publication_auto_approve = FALSE}）として扱い、スコープ管理者が初めて
 * 保存したときに行を作る（遅延作成）。</p>
 *
 * <p>一意キーは migration（V292）と同じ名前でエンティティにも宣言する。テストのスキーマはエンティティから作る
 * （{@code ddl-auto: create}）ため、宣言しないと初回保存の同時実行で2行できる（並行 IT で検出）。</p>
 */
@Entity
@Table(name = "blog_scope_settings", uniqueConstraints = {
        @UniqueConstraint(name = "uq_bss_team", columnNames = "team_id"),
        @UniqueConstraint(name = "uq_bss_org", columnNames = "organization_id")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BlogScopeSettingsEntity extends UuidV7Entity {

    @Column(name = "team_id")
    private Long teamId;

    @Column(name = "organization_id")
    private Long organizationId;

    /** TRUE = 掲載申請を承認不要で即掲載する。 */
    @Column(name = "publication_auto_approve", nullable = false)
    @Builder.Default
    private Boolean publicationAutoApprove = false;

    /** 楽観的ロック。新しい行は 1 から始まる（行が無い状態を応答では 0 と表す）。 */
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

    /** 承認不要設定を変更する。 */
    public void changePublicationAutoApprove(boolean publicationAutoApprove) {
        this.publicationAutoApprove = publicationAutoApprove;
    }
}
