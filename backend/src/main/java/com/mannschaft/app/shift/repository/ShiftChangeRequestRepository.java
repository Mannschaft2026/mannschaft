package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ChangeRequestStatus;
import com.mannschaft.app.shift.ChangeRequestType;
import com.mannschaft.app.shift.entity.ShiftChangeRequestEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * シフト変更依頼リポジトリ。
 */
public interface ShiftChangeRequestRepository extends JpaRepository<ShiftChangeRequestEntity, Long> {

    /**
     * スケジュールの変更依頼一覧を作成日時降順で取得する（ADMIN用）。
     */
    List<ShiftChangeRequestEntity> findAllByScheduleIdOrderByCreatedAtDesc(Long scheduleId);

    /**
     * 特定メンバーのスケジュール内変更依頼一覧を取得する（MEMBER用）。
     */
    List<ShiftChangeRequestEntity> findAllByRequestedByAndScheduleId(Long requestedBy, Long scheduleId);

    /**
     * スケジュールのステータス指定変更依頼一覧を取得する。
     */
    List<ShiftChangeRequestEntity> findAllByScheduleIdAndStatus(Long scheduleId, ChangeRequestStatus status);

    /**
     * 指定ユーザーの当月のオープンコール件数を取得する（月3件上限チェック用）。
     */
    @Query("""
            SELECT COUNT(r) FROM ShiftChangeRequestEntity r
            WHERE r.requestedBy = :userId
              AND r.requestType = :requestType
              AND FUNCTION('YEAR', r.createdAt) = FUNCTION('YEAR', CURRENT_TIMESTAMP)
              AND FUNCTION('MONTH', r.createdAt) = FUNCTION('MONTH', CURRENT_TIMESTAMP)
            """)
    long countByRequestedByAndRequestTypeInCurrentMonth(
            @Param("userId") Long userId,
            @Param("requestType") ChangeRequestType requestType);

    /**
     * 指定スケジュールの OPEN 状態の変更依頼を一括 WITHDRAWN にする（アーカイブ時）。
     * JPQL UPDATE は @PreUpdate を経由しないため updatedAt を明示的に渡す。
     */
    @Modifying
    @Query("""
            UPDATE ShiftChangeRequestEntity cr
            SET cr.status = com.mannschaft.app.shift.ChangeRequestStatus.WITHDRAWN,
                cr.updatedAt = :now
            WHERE cr.scheduleId = :scheduleId
              AND cr.status = com.mannschaft.app.shift.ChangeRequestStatus.OPEN
            """)
    int withdrawOpenRequestsByScheduleId(
            @Param("scheduleId") Long scheduleId,
            @Param("now") LocalDateTime now);

    // ─────────────────────────────────────────────
    // F10.1.1 P1: 管理者向け承認待ち集約（team 単位・read-only）
    // scheduleId 経由で ShiftScheduleEntity.teamId に JOIN し、WHERE に team_id を必須で含める
    // （IDOR/テナント越境防止）。既存は scheduleId 単位のみのため新設。
    // ─────────────────────────────────────────────

    /**
     * 指定チームの指定ステータスのシフト変更依頼の件数を返す。
     * scheduleId → ShiftScheduleEntity.teamId を JOIN して team で絞り込む。
     */
    @Query("""
            SELECT COUNT(r) FROM ShiftChangeRequestEntity r,
                   com.mannschaft.app.shift.entity.ShiftScheduleEntity s
            WHERE r.scheduleId = s.id
              AND s.teamId = :teamId
              AND r.status = :status
            """)
    long countPendingByTeam(@Param("teamId") Long teamId,
                            @Param("status") ChangeRequestStatus status);

    /**
     * 指定チームの指定ステータスのシフト変更依頼を作成日時降順でプレビュー取得する。
     * scheduleId → ShiftScheduleEntity.teamId を JOIN して team で絞り込む。
     */
    @Query("""
            SELECT r FROM ShiftChangeRequestEntity r,
                   com.mannschaft.app.shift.entity.ShiftScheduleEntity s
            WHERE r.scheduleId = s.id
              AND s.teamId = :teamId
              AND r.status = :status
            ORDER BY r.createdAt DESC
            """)
    List<ShiftChangeRequestEntity> findPendingByTeam(@Param("teamId") Long teamId,
                                                     @Param("status") ChangeRequestStatus status,
                                                     Pageable pageable);

    /**
     * 指定の枠で、指定の人が出した OPEN の変更依頼を EXPIRED にする（CMP-261125-2115・マスター裁定 M6）。
     *
     * <p>既存の重なり割当の一回きり削除で、その人を枠から外したときに使う。本人の操作ではないので
     * WITHDRAWN にはしない。一括 UPDATE なので通知のイベントは出ない（周知は Runbook で管理者へ行う）。
     * 版を進め、古い画面からの操作を楽観ロックで弾けるようにする。</p>
     *
     * @return EXPIRED にした件数
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE ShiftChangeRequestEntity cr
            SET cr.status = com.mannschaft.app.shift.ChangeRequestStatus.EXPIRED,
                cr.updatedAt = :now,
                cr.version = cr.version + 1
            WHERE cr.slotId = :slotId
              AND cr.requestedBy = :requestedBy
              AND cr.status = com.mannschaft.app.shift.ChangeRequestStatus.OPEN
            """)
    int expireOpenRequestsBySlotAndRequester(
            @Param("slotId") Long slotId,
            @Param("requestedBy") Long requestedBy,
            @Param("now") LocalDateTime now);
}
