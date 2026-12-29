package com.mannschaft.app.admin.repository;

import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import org.springframework.data.jpa.repository.JpaRepository;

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
}
