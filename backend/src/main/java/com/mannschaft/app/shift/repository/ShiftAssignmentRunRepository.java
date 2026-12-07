package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftAssignmentRunStatus;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * シフト自動割当実行ログリポジトリ。
 */
public interface ShiftAssignmentRunRepository extends JpaRepository<ShiftAssignmentRunEntity, Long> {

    /**
     * スケジュールIDで実行ログを開始日時降順で取得する。
     */
    List<ShiftAssignmentRunEntity> findAllByScheduleIdOrderByStartedAtDescIdDesc(Long scheduleId);

    /**
     * スケジュールIDとステータスで最新の実行ログを1件取得する。
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    Optional<ShiftAssignmentRunEntity> findTopByScheduleIdAndStatusInOrderByStartedAtDescIdDesc(
            Long scheduleId, Collection<ShiftAssignmentRunStatus> statuses);

    @Query("SELECT r.scheduleId FROM ShiftAssignmentRunEntity r WHERE r.id = :id")
    Optional<Long> findScheduleIdByRunId(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ShiftAssignmentRunEntity r WHERE r.id = :id")
    Optional<ShiftAssignmentRunEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * 新しい実行で置き換える旧実行。既に枠へ反映し終えた履歴は対象外。
     */
    @Query("""
            SELECT r FROM ShiftAssignmentRunEntity r
            WHERE r.scheduleId = :scheduleId AND r.id <> :newRunId
              AND (r.status = com.mannschaft.app.shift.ShiftAssignmentRunStatus.SUCCEEDED
                OR (r.status = com.mannschaft.app.shift.ShiftAssignmentRunStatus.CONFIRMED
                    AND EXISTS (SELECT a.id FROM ShiftAssignmentEntity a
                                WHERE a.runId = r.id
                                  AND a.status = com.mannschaft.app.shift.ShiftAssignmentStatus.PROPOSED)))
            """)
    List<ShiftAssignmentRunEntity> findUnfinishedRunsToSupersede(@Param("scheduleId") Long scheduleId,
                                                               @Param("newRunId") Long newRunId);
}
