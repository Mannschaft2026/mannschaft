package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * ブログ記事リビジョンリポジトリ。
 */
public interface BlogPostRevisionRepository extends JpaRepository<BlogPostRevisionEntity, Long> {

    List<BlogPostRevisionEntity> findByBlogPostIdOrderByCreatedAtDesc(Long blogPostId);

    Optional<BlogPostRevisionEntity> findByBlogPostIdAndRevisionNumber(Long blogPostId, Integer revisionNumber);

    long countByBlogPostId(Long blogPostId);

    /** 記事の最大リビジョン番号（リビジョンが無ければ空）。採番は件数ではなくこれを基準にする。 */
    @Query("SELECT MAX(r.revisionNumber) FROM BlogPostRevisionEntity r WHERE r.blogPostId = :blogPostId")
    Optional<Integer> findMaxRevisionNumberByBlogPostId(@Param("blogPostId") Long blogPostId);

    /** 番号の新しい順（保持上限を超えた古い版の特定に使う）。 */
    List<BlogPostRevisionEntity> findByBlogPostIdOrderByRevisionNumberDesc(Long blogPostId);

    Optional<BlogPostRevisionEntity> findFirstByBlogPostIdOrderByRevisionNumberAsc(Long blogPostId);
}
