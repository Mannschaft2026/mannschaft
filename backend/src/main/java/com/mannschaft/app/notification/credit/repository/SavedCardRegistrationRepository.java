package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardRegistrationEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

public interface SavedCardRegistrationRepository extends JpaRepository<SavedCardRegistrationEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select r from SavedCardRegistrationEntity r
            where r.id = :id and r.organizationId = :org and r.actorId = :actor
            """)
    Optional<SavedCardRegistrationEntity> lockRegistration(@Param("id") UUID id, @Param("org") Long org,
                                                           @Param("actor") Long actor);

    @Modifying
    @Query("""
            update SavedCardRegistrationEntity r set r.cancelled = true
            where r.organizationId = :org and r.actorId = :actor and r.savedCardId is null
                and r.expiresAt > :now and r.cancelled = false
            """)
    void cancelUnfinished(@Param("org") Long org, @Param("actor") Long actor, @Param("now") LocalDateTime now);
}
