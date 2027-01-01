package com.mannschaft.app.common.storage.quota.repository;

import com.mannschaft.app.common.storage.quota.entity.StorageUsageLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * F13 ストレージ使用量変動ログのリポジトリ（INSERT のみ）。
 */
public interface StorageUsageLogRepository extends JpaRepository<StorageUsageLogEntity, Long> {

    /**
     * 1 ファイルの計上の残り（加算 − 減算）。契約行をロックした後に呼ぶこと。
     *
     * <p>参照 ID は表ごとの連番なので、機能種別と参照テーブル名も合わせて照合する（別機能の同じ ID を取り違えない）。
     * 契約 ID の索引（{@code idx_sul_sub}）で絞る。</p>
     */
    @Query("""
            SELECT COALESCE(SUM(CASE WHEN l.action = 'UPLOAD' THEN 1 ELSE -1 END), 0) AS fileCount,
                   COALESCE(SUM(l.deltaBytes), 0) AS bytes
            FROM StorageUsageLogEntity l
            WHERE l.subscriptionId = :subscriptionId
              AND l.featureType = :featureType
              AND l.referenceType = :referenceType
              AND l.referenceId = :referenceId
              AND l.action IN ('UPLOAD', 'DELETE')
            """)
    UsageBalance findUsageBalance(@Param("subscriptionId") Long subscriptionId,
                                  @Param("featureType") String featureType,
                                  @Param("referenceType") String referenceType,
                                  @Param("referenceId") Long referenceId);

    /** {@link #findUsageBalance} の結果。 */
    interface UsageBalance {
        long getFileCount();

        long getBytes();
    }
}
