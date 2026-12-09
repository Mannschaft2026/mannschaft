package com.mannschaft.app.parking.repository;

import com.mannschaft.app.parking.VisitorReservationStatus;
import com.mannschaft.app.parking.entity.ParkingVisitorReservationEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

/**
 * 来場者予約リポジトリ。
 */
public interface ParkingVisitorReservationRepository extends JpaRepository<ParkingVisitorReservationEntity, Long> {

    Page<ParkingVisitorReservationEntity> findBySpaceIdIn(List<Long> spaceIds, Pageable pageable);

    Page<ParkingVisitorReservationEntity> findBySpaceIdInAndReservedDate(List<Long> spaceIds, LocalDate date, Pageable pageable);

    /** 本人（予約者）の予約だけをページング取得する。絞り込みは DB で行うため件数・総ページ数も本人分になる（CMP-261202-0039）。 */
    Page<ParkingVisitorReservationEntity> findBySpaceIdInAndReservedBy(List<Long> spaceIds, Long reservedBy, Pageable pageable);

    /** 本人（予約者）の指定日の予約だけをページング取得する（CMP-261202-0039）。 */
    Page<ParkingVisitorReservationEntity> findBySpaceIdInAndReservedDateAndReservedBy(
            List<Long> spaceIds, LocalDate date, Long reservedBy, Pageable pageable);

    long countByReservedByAndReservedDateAndStatusNotIn(Long reservedBy, LocalDate date, List<VisitorReservationStatus> excludeStatuses);

    List<ParkingVisitorReservationEntity> findBySpaceIdAndReservedDateAndStatusNotIn(Long spaceId, LocalDate date, List<VisitorReservationStatus> excludeStatuses);

    List<ParkingVisitorReservationEntity> findBySpaceIdInAndReservedDateAndStatusNotIn(List<Long> spaceIds, LocalDate date, List<VisitorReservationStatus> excludeStatuses);
}
