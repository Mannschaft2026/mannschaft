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
