package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * シフトスケジュールリポジトリ。
 */
public interface ShiftScheduleRepository extends JpaRepository<ShiftScheduleEntity, Long> {

    /**
     * スケジュールの所属チーム ID を、論理削除済みでも解決する（本人経路の親チーム上限の判定用。CMP-261124-0159 PR-W5）。
     * 通常の読み取りは論理削除を隠すが、親が消えても子（変更依頼）は残るため、認可用のチームは別に引く。
     */
    @Query(value = "SELECT team_id FROM shift_schedules WHERE id = :id", nativeQuery = true)
    Optional<Long> findTeamIdIncludingDeleted(@Param("id") Long id);

    /** 枠 ID から所属チーム ID を、論理削除済みの枠・親でも解決する（交代の本人経路の上限判定用）。 */
    @Query(value = "SELECT s.team_id FROM shift_slots sl JOIN shift_schedules s ON s.id = sl.schedule_id "
            + "WHERE sl.id = :slotId", nativeQuery = true)
    Optional<Long> findTeamIdBySlotIdIncludingDeleted(@Param("slotId") Long slotId);

    /** 親削除と子の作成・更新を同じ親行のロックで直列化する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM ShiftScheduleEntity s WHERE s.id = :id")
    Optional<ShiftScheduleEntity> findByIdForUpdate(@Param("id") Long id);

    /** 同じ親行をDB内で待たずにロックする。MySQLでは FOR UPDATE NOWAIT。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "0"))
    @Query("SELECT s FROM ShiftScheduleEntity s WHERE s.id = :id")
    Optional<ShiftScheduleEntity> findByIdForUpdateNoWait(@Param("id") Long id);

    /**
     * チームのシフトスケジュール一覧を開始日降順で取得する。
     */
    List<ShiftScheduleEntity> findByTeamIdOrderByStartDateDesc(Long teamId);

    /**
     * チームとステータスでシフトスケジュールを取得する。
     */
    List<ShiftScheduleEntity> findByTeamIdAndStatus(Long teamId, ShiftScheduleStatus status);

    /**
     * チームIDとIDでシフトスケジュールを取得する。
     */
    Optional<ShiftScheduleEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * チームの期間指定でシフトスケジュールを取得する。
     */
    List<ShiftScheduleEntity> findByTeamIdAndStartDateBetweenOrderByStartDateDesc(
            Long teamId, LocalDate from, LocalDate to);

    /**
     * 特定ステータスのスケジュール一覧を取得する（自動遷移用）。
     */
    List<ShiftScheduleEntity> findByStatus(ShiftScheduleStatus status);

    /**
     * 48h リマインド対象: COLLECTING・48hフラグ未送信・期限が now〜now+48h 以内。
     */
    @Query("""
            SELECT s FROM ShiftScheduleEntity s
            WHERE s.status = 'COLLECTING'
              AND s.isReminderSent48h = FALSE
              AND s.requestDeadline IS NOT NULL
              AND s.requestDeadline BETWEEN :now AND :threshold48h
              AND s.deletedAt IS NULL
            """)
    List<ShiftScheduleEntity> findFor48hReminder(
            @Param("now") LocalDateTime now,
            @Param("threshold48h") LocalDateTime threshold48h);

    /**
     * 24h リマインド対象: COLLECTING・24hフラグ未送信・期限が now〜now+24h 以内。
     */
    @Query("""
            SELECT s FROM ShiftScheduleEntity s
            WHERE s.status = 'COLLECTING'
              AND s.isReminderSent = FALSE
              AND s.requestDeadline IS NOT NULL
              AND s.requestDeadline BETWEEN :now AND :threshold24h
              AND s.deletedAt IS NULL
            """)
    List<ShiftScheduleEntity> findFor24hReminder(
            @Param("now") LocalDateTime now,
            @Param("threshold24h") LocalDateTime threshold24h);

    /**
     * 48h リマインドの送信済みフラグを条件付きで取得（先取り）する。更新件数が 1 のときだけ取得できたことを意味する。
     * 配送リスナーが配送前に呼び、並行・重複した配送を排他する（Issue #2997 G6）。
     * bulk UPDATE は @Version を自動では進めないため {@code version = version + 1} を明示する
     * <b>受付中（COLLECTING）に限る</b>: 受付を終えた（PUBLISHED 等）スケジュールには version を進めない。
     * 遅れて走った claim / release が version を進めると、{@code ShiftAutoArchiveBatchService} が 1 TX で全件保存する際に
     * 楽観ロック例外で全件巻き戻るため。受付を終えていればリマインドは不要で、更新 0 件 = 配送しない。
     * （古い version を持つ通常編集の保存が楽観ロック例外になり、フラグを巻き戻さない。例外は既存の
     * GlobalExceptionHandler が ObjectOptimisticLockingFailureException として写像する）。
     */
    @Modifying
    @Query("UPDATE ShiftScheduleEntity s SET s.isReminderSent48h = TRUE, s.version = s.version + 1 WHERE s.id = :id AND s.status = 'COLLECTING' AND s.isReminderSent48h = FALSE")
    int claimReminder48h(@Param("id") Long id);

    /** 24h リマインドの送信済みフラグを条件付きで取得（先取り）する。 */
    @Modifying
    @Query("UPDATE ShiftScheduleEntity s SET s.isReminderSent = TRUE, s.version = s.version + 1 WHERE s.id = :id AND s.status = 'COLLECTING' AND s.isReminderSent = FALSE")
    int claimReminder24h(@Param("id") Long id);

    /** 48h リマインドのフラグを戻す（全員配送失敗時。次回バッチで再送される）。 */
    @Modifying
    @Query("UPDATE ShiftScheduleEntity s SET s.isReminderSent48h = FALSE, s.version = s.version + 1 WHERE s.id = :id AND s.status = 'COLLECTING' AND s.isReminderSent48h = TRUE")
    int releaseReminder48h(@Param("id") Long id);

    /** 24h リマインドのフラグを戻す（全員配送失敗時）。 */
    @Modifying
    @Query("UPDATE ShiftScheduleEntity s SET s.isReminderSent = FALSE, s.version = s.version + 1 WHERE s.id = :id AND s.status = 'COLLECTING' AND s.isReminderSent = TRUE")
    int releaseReminder24h(@Param("id") Long id);

    /** 予約中の親が先頭の枠を埋めないよう、ロックなしで暫定候補のIDだけを取る。 */
    @Query("""
            SELECT s.id FROM ShiftScheduleEntity s
            WHERE s.status = 'PUBLISHED'
              AND s.endDate < :cutoffDate
              AND s.deletedAt IS NULL
              AND NOT EXISTS (
                  SELECT r.id FROM ShiftPublicationReservationEntity r WHERE r.activeScheduleId = s.id
              )
            ORDER BY s.id
            """)
    List<Long> findPublishedExpiredCandidateIds(
            @Param("cutoffDate") LocalDate cutoffDate,
            Pageable pageable);

    /**
     * ARCHIVED かつ updatedAt が cutoff より前のスケジュール ID を返す（希望物理削除用）。
     */
    @Query("""
            SELECT s.id FROM ShiftScheduleEntity s
            WHERE s.status = 'ARCHIVED'
              AND s.updatedAt < :cutoff
              AND EXISTS (SELECT r.id FROM ShiftRequestEntity r WHERE r.scheduleId = s.id)
            ORDER BY s.id
            """)
    List<Long> findArchivedScheduleIdsOlderThan(
            @Param("cutoff") LocalDateTime cutoff,
            Pageable pageable);
}
