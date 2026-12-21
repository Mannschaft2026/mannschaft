package com.mannschaft.app.cms.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * ブログ記事リビジョンエンティティ。
 */
@Entity
@Table(name = "blog_post_revisions", uniqueConstraints = @UniqueConstraint(
        name = "uq_bpr_post_revision", columnNames = {"blog_post_id", "revision_number"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BlogPostRevisionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long blogPostId;

    @Column(nullable = false)
    private Integer revisionNumber;

    @Column(nullable = false, length = 200)
    private String title;

    /** 本文。入力上限 50000 字を和文（3 バイト/字）でも収めるため MEDIUMTEXT（CMP-261208-0559）。 */
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String body;

    private Long editorId;

    @Column(length = 200)
    private String changeSummary;

    @Column(nullable = false)
    @Builder.Default
    private LocalDateTime createdAt = LocalDateTime.now();
}
