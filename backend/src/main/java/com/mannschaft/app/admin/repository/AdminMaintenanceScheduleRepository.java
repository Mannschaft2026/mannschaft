package com.mannschaft.app.admin.repository;

import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * メンテナンススケジュールリポジトリ（管理機能用）。
 */
public interface AdminMaintenanceScheduleRepository extends JpaRepository<MaintenanceScheduleEntity, Long> {

    /**
     * ステータス別にメンテナンススケジュール一覧を取得する。
     */
    List<MaintenanceScheduleEntity> findByStatusOrderByStartsAtAsc(MaintenanceStatus status);

    /**
     * ステータスが指定値のいずれかのスケジュールを取得する。
     */
    List<MaintenanceScheduleEntity> findByStatusInOrderByStartsAtDesc(List<MaintenanceStatus> statuses);

    /**
     * 開始日時が期間内（両端を含む）の予定を、早い順に取得する。
     */
    List<MaintenanceScheduleEntity> findByStatusAndStartsAtBetweenOrderByStartsAtAsc(
            MaintenanceStatus status, LocalDateTime from, LocalDateTime to);

    /**
     * ステータス別のメンテナンス数を取得する。
     */
    long countByStatus(MaintenanceStatus status);

    /**
     * 期間が重なる未完了（SCHEDULED・ACTIVE）の予定があるか。終了と開始が同時刻なら重ならない。
     *
     * @param excludedId 判定から除く予定（変更する予定自身）。登録では null
     */
    @Query("""
            SELECT COUNT(s) > 0 FROM AdminMaintenanceScheduleEntity s
            WHERE s.status IN (com.mannschaft.app.admin.MaintenanceStatus.SCHEDULED,
                               com.mannschaft.app.admin.MaintenanceStatus.ACTIVE)
              AND s.startsAt < :endsAt AND s.endsAt > :startsAt
              AND (:excludedId IS NULL OR s.id <> :excludedId)
            """)
    boolean existsOverlapping(@Param("startsAt") LocalDateTime startsAt, @Param("endsAt") LocalDateTime endsAt,
                              @Param("excludedId") Long excludedId);

    /**
     * 終了時刻に達した実施中の予定と、開始時刻に達した未開始の予定の ID。
     * 同時刻の引き継ぎができるよう、終える予定を先に、始める予定を開始の早い順で後に返す。
     */
    @Query("""
            SELECT s.id FROM AdminMaintenanceScheduleEntity s
            WHERE (s.status = com.mannschaft.app.admin.MaintenanceStatus.ACTIVE AND s.endsAt <= :now)
               OR (s.status = com.mannschaft.app.admin.MaintenanceStatus.SCHEDULED AND s.startsAt <= :now)
            ORDER BY CASE WHEN s.status = com.mannschaft.app.admin.MaintenanceStatus.ACTIVE THEN 0 ELSE 1 END,
                     s.startsAt, s.id
            """)
    List<Long> findDueIds(@Param("now") LocalDateTime now);

    /**
     * 事前通知を送る回があるかもしれない、開始前の SCHEDULED の予定。
     *
     * @param registeredSince この時刻以降に登録した予定は、登録時の回の候補
     * @param startsUntil     開始がこの時刻以前の予定は、24時間前・1時間前の回の候補
     */
    @Query("""
            SELECT s FROM AdminMaintenanceScheduleEntity s
            WHERE s.status = com.mannschaft.app.admin.MaintenanceStatus.SCHEDULED AND s.startsAt > :now
              AND (s.registeredNoticeBaseAt >= :registeredSince OR s.startsAt <= :startsUntil)
            ORDER BY s.startsAt, s.id
            """)
    List<MaintenanceScheduleEntity> findNoticeCandidates(@Param("now") LocalDateTime now,
                                                        @Param("registeredSince") Instant registeredSince,
                                                        @Param("startsUntil") LocalDateTime startsUntil);
}
