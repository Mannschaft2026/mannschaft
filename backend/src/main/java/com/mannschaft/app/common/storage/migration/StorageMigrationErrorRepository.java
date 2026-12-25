package com.mannschaft.app.common.storage.migration;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * F13 Phase 5-b ストレージパス移行エラーリポジトリ。
 */
public interface StorageMigrationErrorRepository extends JpaRepository<StorageMigrationErrorEntity, Long> {

    /**
     * 未解決エラー件数を返す。
     *
     * @return 未解決（resolved_at IS NULL）のエラー件数
     */
    long countByResolvedAtIsNull();

    /**
     * 未解決エラーを作成日時昇順でページング取得する。
     *
     * @param pageable ページング条件
     * @return 未解決エラーリスト
     */
    List<StorageMigrationErrorEntity> findByResolvedAtIsNullOrderByCreatedAtAsc(Pageable pageable);

    /**
     * 数値 ID の対象に残る未解決エラーを解消する。
     *
     * @return 解消した件数
     */
    @Modifying
    @Query("UPDATE StorageMigrationErrorEntity e SET e.resolvedAt = :resolvedAt "
            + "WHERE e.referenceType = :referenceType AND e.referenceId = :referenceId AND e.resolvedAt IS NULL")
    int resolveByReferenceId(@Param("referenceType") String referenceType,
                             @Param("referenceId") Long referenceId,
                             @Param("resolvedAt") LocalDateTime resolvedAt);

    /**
     * UUID 主キーの対象に残る未解決エラーを解消する。
     *
     * @return 解消した件数
     */
    @Modifying
    @Query("UPDATE StorageMigrationErrorEntity e SET e.resolvedAt = :resolvedAt "
            + "WHERE e.referenceType = :referenceType AND e.referenceUuid = :referenceUuid AND e.resolvedAt IS NULL")
    int resolveByReferenceUuid(@Param("referenceType") String referenceType,
                               @Param("referenceUuid") UUID referenceUuid,
                               @Param("resolvedAt") LocalDateTime resolvedAt);
}
