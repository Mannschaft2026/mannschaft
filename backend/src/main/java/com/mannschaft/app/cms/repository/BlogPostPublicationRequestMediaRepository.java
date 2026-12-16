package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 申請中の画像の固定のリポジトリ（CMP-261207-0834）。
 */
public interface BlogPostPublicationRequestMediaRepository
        extends JpaRepository<BlogPostPublicationRequestMediaEntity, UUID> {

    /** 申請の固定行。 */
    List<BlogPostPublicationRequestMediaEntity> findByPublicationRequestId(UUID publicationRequestId);

    /** 固定行の有無（いずれかの申請がそのキーを固定しているか）。 */
    boolean existsByS3Key(String s3Key);

    /**
     * 申請の固定を一括で解く（取消・却下・承認で複製が済んだ時点）。ほかの申請の固定は残す。
     *
     * @return 削除した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM BlogPostPublicationRequestMediaEntity m WHERE m.publicationRequestId IN :requestIds")
    int deleteByPublicationRequestIdIn(@Param("requestIds") Collection<UUID> requestIds);
}
