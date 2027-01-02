package com.mannschaft.app.parking.repository;

import com.mannschaft.app.parking.ApplicationSourceType;
import com.mannschaft.app.parking.ParkingApplicationStatus;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 区画申請リポジトリ。
 */
public interface ParkingApplicationRepository extends JpaRepository<ParkingApplicationEntity, Long>,
        JpaSpecificationExecutor<ParkingApplicationEntity> {

    Page<ParkingApplicationEntity> findBySpaceIdIn(List<Long> spaceIds, Pageable pageable);

    Page<ParkingApplicationEntity> findBySpaceIdInAndStatus(List<Long> spaceIds, ParkingApplicationStatus status, Pageable pageable);

    /** 本人分のみの一覧（MANAGE_PARKING を持たない閲覧者向け。CMP-260930-0233）。 */
    Page<ParkingApplicationEntity> findBySpaceIdInAndUserId(List<Long> spaceIds, Long userId, Pageable pageable);

    Page<ParkingApplicationEntity> findBySpaceIdInAndUserIdAndStatus(
            List<Long> spaceIds, Long userId, ParkingApplicationStatus status, Pageable pageable);

    Optional<ParkingApplicationEntity> findBySpaceIdAndUserIdAndStatusIn(Long spaceId, Long userId, List<ParkingApplicationStatus> statuses);

    List<ParkingApplicationEntity> findBySpaceIdAndStatus(Long spaceId, ParkingApplicationStatus status);

    @Query("SELECT a.spaceId FROM ParkingApplicationEntity a WHERE a.id = :id")
    Optional<Long> findSpaceIdById(@Param("id") Long id);

    boolean existsBySpaceIdAndUserIdAndStatusIn(Long spaceId, Long userId, List<ParkingApplicationStatus> statuses);

    List<ParkingApplicationEntity> findBySpaceIdAndSourceTypeAndStatusIn(
            Long spaceId, ApplicationSourceType sourceType, List<ParkingApplicationStatus> statuses);

    @Query("""
            SELECT a FROM ParkingApplicationEntity a
            WHERE a.spaceId IN :spaceIds
              AND a.sourceType = com.mannschaft.app.parking.ApplicationSourceType.VACANCY
              AND (
                a.status = com.mannschaft.app.parking.ParkingApplicationStatus.LOTTERY_PENDING
                OR (a.status = com.mannschaft.app.parking.ParkingApplicationStatus.PENDING
                    AND EXISTS (SELECT 1 FROM ParkingSpaceEntity s WHERE s.id = a.spaceId
                        AND s.allocationMethod = com.mannschaft.app.parking.AllocationMethod.LOTTERY))
            )
            """)
    Page<ParkingApplicationEntity> findLotteryReviewPage(@Param("spaceIds") List<Long> spaceIds, Pageable pageable);

    long countBySpaceIdInAndStatus(List<Long> spaceIds, ParkingApplicationStatus status);
}
