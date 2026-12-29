package com.mannschaft.app.incident.repository;

import com.mannschaft.app.incident.entity.IncidentEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * インシデントリポジトリ。
 */
public interface IncidentRepository extends JpaRepository<IncidentEntity, Long> {

    /**
     * ID で未削除のインシデントを取得する。
     */
    Optional<IncidentEntity> findByIdAndDeletedAtIsNull(Long id);

    /**
     * ID で未削除のインシデントを、行をロックして取得する（同じインシデントへの割当を直列化する）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM IncidentEntity i WHERE i.id = :id AND i.deletedAt IS NULL")
    Optional<IncidentEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * スコープに紐づく未削除インシデントを作成日時降順で取得する。
     */
    List<IncidentEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            String scopeType, Long scopeId);

    /**
     * スコープに紐づく未削除インシデントを、status 絞り込み（任意）付きで DB ページングして取得する
     * （CMP-028 Phase D）。{@code status} が {@code null} の場合は全 status を対象とする。
     * 総件数も本クエリの COUNT 派生クエリで DB が算出する（{@code Page#getTotalElements()}）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param status    ステータスフィルタ（{@code null} なら全件）
     * @param pageable  ページング情報
     * @return インシデントのページ
     */
    @Query(value = """
            SELECT i FROM IncidentEntity i
            WHERE i.scopeType = :scopeType
              AND i.scopeId = :scopeId
              AND i.deletedAt IS NULL
              AND (:status IS NULL OR i.status = :status)
              AND (:canViewAll = true OR i.reportedBy = :userId OR EXISTS (
                  SELECT 1 FROM IncidentAssignmentEntity assignment
                  WHERE assignment.incidentId = i.id
                    AND assignment.userId = :userId
                    AND assignment.assigneeType = 'USER'
              ))
            ORDER BY i.createdAt DESC
            """, countQuery = """
            SELECT COUNT(i) FROM IncidentEntity i
            WHERE i.scopeType = :scopeType
              AND i.scopeId = :scopeId
              AND i.deletedAt IS NULL
              AND (:status IS NULL OR i.status = :status)
              AND (:canViewAll = true OR i.reportedBy = :userId OR EXISTS (
                  SELECT 1 FROM IncidentAssignmentEntity assignment
                  WHERE assignment.incidentId = i.id
                    AND assignment.userId = :userId
                    AND assignment.assigneeType = 'USER'
              ))
            """)
    Page<IncidentEntity> findVisibleByScopeTypeAndScopeIdAndStatus(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("status") String status,
            @Param("userId") Long userId,
            @Param("canViewAll") boolean canViewAll,
            Pageable pageable);

    /**
     * SLA 超過対象（期限を過ぎ、超過フラグが未設定で、RESOLVED / CONFIRMED / CLOSED 以外）の
     * 未削除インシデントを取得する。
     *
     * <p>{@code sla_deadline} は Hibernate が UTC で保存するため、比較する {@code now} も JPQL で束縛して
     * 同じ変換を通す（生 SQL だと JST のまま比較され、最大 9 時間早く超過になる）。</p>
     *
     * @param now 現在日時（JVM 既定タイムゾーン）
     * @return SLA 超過対象のインシデント
     */
    @Query("""
            SELECT i FROM IncidentEntity i
            WHERE i.slaDeadline < :now
              AND i.isSlaBreached = false
              AND i.status NOT IN ('RESOLVED', 'CONFIRMED', 'CLOSED')
              AND i.deletedAt IS NULL
            """)
    List<IncidentEntity> findSlaBreachTargets(@Param("now") LocalDateTime now);

    /**
     * 報告者 ID で未削除インシデントを取得する。
     */
    List<IncidentEntity> findByReportedByAndDeletedAtIsNull(Long reportedBy);
}
