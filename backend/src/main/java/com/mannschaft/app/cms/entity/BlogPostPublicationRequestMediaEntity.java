package com.mannschaft.app.cms.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

/**
 * 申請中のスナップショットが参照する画像の固定（CMP-261207-0834。仕様 F06.1
 * {@code blog_post_publication_request_media}）。
 *
 * <p>申請後に作者が個人側の本文から画像を外すと {@code blog_media_uploads.blog_post_id} が NULL に戻り、
 * 72 時間後の孤立掃除で消える。これを防ぐため、申請時に固定するキーをここへ記録し、孤立掃除はここに参照がある
 * キーを消さない。申請が REJECTED・CANCELLED になった時点、または承認で複製が済んだ時点で行を消す。
 * 申請行の削除に連れて消える（FK CASCADE。同一ドメイン）。</p>
 */
@Entity
@Table(name = "blog_post_publication_request_media", uniqueConstraints = {
        @UniqueConstraint(name = "uq_bpprm_request_key", columnNames = {"publication_request_id", "s3_key"})
}, indexes = {
        @jakarta.persistence.Index(name = "idx_bpprm_key", columnList = "s3_key")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BlogPostPublicationRequestMediaEntity extends UuidV7Entity {

    @Column(name = "publication_request_id", nullable = false)
    private UUID publicationRequestId;

    /** スナップショットが参照する個人スコープの r2Key。 */
    @Column(name = "s3_key", nullable = false, length = 500)
    private String s3Key;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}
