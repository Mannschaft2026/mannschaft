package com.mannschaft.app.moderation.person;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;
import java.util.UUID;

public interface PersonReportRepository extends JpaRepository<PersonReportEntity, UUID> {
    boolean existsByScopeTypeAndScopeIdAndReporterUserIdAndTargetUserIdAndStatus(
            String type, Long scope, Long reporter, Long target, String status);

    @Query("select r.createdAt from PersonReportEntity r where r.reporterUserId = :actor and r.scopeType = 'PLATFORM' "
            + "and r.scopeId = 0 and r.createdAt > :since order by r.createdAt asc")
    java.util.List<java.time.Instant> findRecentPlatformDates(@Param("actor") Long actor,
            @Param("since") java.time.Instant since, Pageable pageable);

    @Query("select r from PersonReportEntity r where r.scopeType = 'PLATFORM' and r.scopeId = 0 "
            + "and (r.reporterUserId is null or r.reporterUserId <> :actor) "
            + "and (r.targetUserId is null or r.targetUserId <> :actor) order by r.createdAt desc, r.id desc")
    Page<PersonReportEntity> findPlatformVisible(@Param("actor") Long actor, Pageable pageable);

    @Query("select r from PersonReportEntity r where r.id = :id and r.scopeType = 'PLATFORM' and r.scopeId = 0 "
            + "and (r.reporterUserId is null or r.reporterUserId <> :actor) "
            + "and (r.targetUserId is null or r.targetUserId <> :actor)")
    Optional<PersonReportEntity> findPlatformVisibleOne(@Param("id") UUID id, @Param("actor") Long actor);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from PersonReportEntity r where r.id = :id and r.scopeType = 'PLATFORM' and r.scopeId = 0 "
            + "and (r.reporterUserId is null or r.reporterUserId <> :actor) "
            + "and (r.targetUserId is null or r.targetUserId <> :actor)")
    Optional<PersonReportEntity> findPlatformVisibleForUpdate(@Param("id") UUID id, @Param("actor") Long actor);

    @Query("select r from PersonReportEntity r where r.scopeType = :type and r.scopeId = :scope "
            + "and (r.targetUserId is null or r.targetUserId <> :actor) order by r.createdAt desc, r.id desc")
    Page<PersonReportEntity> findVisible(@Param("type") String type, @Param("scope") Long scope,
                                         @Param("actor") Long actor, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from PersonReportEntity r where r.id = :id and r.scopeType = :type and r.scopeId = :scope "
            + "and (r.targetUserId is null or r.targetUserId <> :actor)")
    Optional<PersonReportEntity> findVisibleForUpdate(@Param("id") UUID id, @Param("type") String type,
                                                       @Param("scope") Long scope, @Param("actor") Long actor);

    @Query("select r from PersonReportEntity r where r.id = :id and r.scopeType = :type and r.scopeId = :scope "
            + "and (r.targetUserId is null or r.targetUserId <> :actor)")
    Optional<PersonReportEntity> findVisibleOne(@Param("id") UUID id, @Param("type") String type,
                                                 @Param("scope") Long scope, @Param("actor") Long actor);
}
