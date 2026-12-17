package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPenaltyEvidence;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverEntity;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RecruitmentNoShowWaiverRepository extends JpaRepository<RecruitmentNoShowWaiverEntity, UUID> {

    String REFERENCE = """
            SELECT w.id AS operationId, w.scopeType AS scopeType, w.scopeId AS scopeId
            FROM RecruitmentNoShowWaiverEntity w
            WHERE w.id = :operationId
            """;

    String DETAIL = """
            SELECT w.id AS operationId, w.createdAt AS createdAt, w.scopeType AS scopeType,
                w.scopeId AS scopeId, w.selectedCount AS selectedCount, w.outcome AS outcome,
                w.actorUserId AS actorUserId, w.targetUserId AS targetUserId,
                CASE WHEN :includeReason = true THEN w.reason ELSE null END AS reason
            FROM RecruitmentNoShowWaiverEntity w
            WHERE w.id = :operationId
            """;

    String NOTIFICATION_REFERENCE = """
            SELECT l.noShowRecordId AS noShowRecordId,
                w.id AS operationId, w.scopeType AS scopeType, w.scopeId AS scopeId
            FROM RecruitmentNoShowWaiverRecordEntity l
            JOIN RecruitmentNoShowWaiverEntity w ON w.id = l.waiverId
            WHERE l.noShowRecordId IN :sourceIds
              AND l.noShowRecordId = (
                  SELECT MIN(c.noShowRecordId) FROM RecruitmentNoShowWaiverRecordEntity c
                  WHERE c.waiverId = w.id)
            """;

    @Query("""
            SELECT w.createdAt FROM RecruitmentNoShowWaiverEntity w
            WHERE w.actorUserId = :actorUserId AND w.targetUserId = :targetUserId AND w.actualLift = true
            ORDER BY w.createdAt DESC, w.id DESC
            """)
    List<Instant> findLatestActualLift(
            @Param("actorUserId") Long actorUserId, @Param("targetUserId") Long targetUserId, Limit limit);

    @Query("""
            SELECT w.id FROM RecruitmentNoShowWaiverEntity w
            WHERE w.actorUserId = :actorUserId AND w.targetUserId = :targetUserId AND w.qualifyingRelease = true
            ORDER BY w.createdAt DESC, w.id DESC
            """)
    List<UUID> findLatestQualifying(
            @Param("actorUserId") Long actorUserId, @Param("targetUserId") Long targetUserId, Limit limit);

    @Modifying
    @Query("""
            UPDATE RecruitmentNoShowWaiverEntity w SET w.reason = null
            WHERE w.scopeType = :scopeType AND w.scopeId = :scopeId
              AND w.scopeClosureGeneration < :deletionGeneration AND w.reason IS NOT NULL
            """)
    int eraseReasonsBefore(
            @Param("scopeType") RecruitmentScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("deletionGeneration") long deletionGeneration);

    @Query("""
            SELECT DISTINCT w.scopeId FROM RecruitmentNoShowWaiverEntity w
            WHERE w.scopeType = :scopeType AND w.scopeId > :afterScopeId
            ORDER BY w.scopeId
            """)
    List<Long> findRecordedScopeIdsAfter(
            @Param("scopeType") RecruitmentScopeType scopeType, @Param("afterScopeId") long afterScopeId, Limit limit);

    @Query(REFERENCE + " AND w.targetUserId = :targetUserId")
    Optional<ReferenceRow> findTargetReference(
            @Param("operationId") UUID operationId, @Param("targetUserId") Long targetUserId);

    @Query(REFERENCE + " AND w.scopeType = :scopeType AND w.scopeId = :scopeId")
    Optional<ReferenceRow> findScopeReference(
            @Param("operationId") UUID operationId, @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId);

    @Query(REFERENCE)
    Optional<ReferenceRow> findSystemReference(@Param("operationId") UUID operationId);

    @Query(DETAIL + " AND w.targetUserId = :targetUserId")
    Optional<DetailRow> findTargetDetail(
            @Param("operationId") UUID operationId, @Param("targetUserId") Long targetUserId,
            @Param("includeReason") boolean includeReason);

    @Query(DETAIL + " AND w.scopeType = :scopeType AND w.scopeId = :scopeId")
    Optional<DetailRow> findScopeDetail(
            @Param("operationId") UUID operationId, @Param("scopeType") RecruitmentScopeType scopeType,
            @Param("scopeId") Long scopeId, @Param("includeReason") boolean includeReason);

    @Query(DETAIL)
    Optional<DetailRow> findSystemDetail(
            @Param("operationId") UUID operationId, @Param("includeReason") boolean includeReason);

    @Query("""
            SELECT w.actualLift AS actualLift, w.qualifyingRelease AS qualifyingRelease,
                w.repeatAlertRequested AS repeatAlertRequested, w.priorQualifyingCount AS priorQualifyingCount,
                w.penaltyEvidence AS penalties
            FROM RecruitmentNoShowWaiverEntity w WHERE w.id = :operationId
            """)
    Optional<SystemEvidenceRow> findSystemEvidence(@Param("operationId") UUID operationId);

    @Query(NOTIFICATION_REFERENCE + " AND w.targetUserId = :targetUserId")
    List<NotificationReferenceRow> findTargetNotificationReferences(
            @Param("targetUserId") Long targetUserId, @Param("sourceIds") Collection<Long> sourceIds);

    @Query(NOTIFICATION_REFERENCE + " AND w.repeatAlertRequested = true")
    List<NotificationReferenceRow> findRepeatNotificationReferences(@Param("sourceIds") Collection<Long> sourceIds);

    @Query("""
            SELECT l.noShowRecordId AS noShowRecordId, r.recordedAt AS recordedAt
            FROM RecruitmentNoShowWaiverRecordEntity l
            LEFT JOIN RecruitmentNoShowRecordEntity r ON r.id = l.noShowRecordId AND r.userId = :targetUserId
            WHERE l.waiverId = :operationId
            ORDER BY l.noShowRecordId
            """)
    List<SelectedRow> findSelectedRecords(
            @Param("operationId") UUID operationId, @Param("targetUserId") Long targetUserId);

    @Query("""
            SELECT w.id AS operationId, w.createdAt AS createdAt, w.outcome AS outcome,
                w.selectedCount AS selectedCount, w.scopeType AS scopeType, w.scopeId AS scopeId,
                l.noShowRecordId AS noShowRecordId, r.recordedAt AS recordedAt
            FROM RecruitmentNoShowWaiverEntity w
            JOIN RecruitmentNoShowWaiverRecordEntity l ON l.waiverId = w.id
            LEFT JOIN RecruitmentNoShowRecordEntity r ON r.id = l.noShowRecordId AND r.userId = w.targetUserId
            WHERE w.targetUserId = :targetUserId
            ORDER BY w.createdAt DESC, w.id DESC, l.noShowRecordId
            """)
    List<PersonalDataRow> findTargetPersonalData(@Param("targetUserId") Long targetUserId);

    interface ReferenceRow {
        UUID getOperationId();
        RecruitmentScopeType getScopeType();
        Long getScopeId();
    }

    interface NotificationReferenceRow extends ReferenceRow {
        Long getNoShowRecordId();
    }

    interface DetailRow extends ReferenceRow {
        Instant getCreatedAt();
        int getSelectedCount();
        RecruitmentNoShowWaiverOutcome getOutcome();
        String getReason();
        Long getActorUserId();
        Long getTargetUserId();
    }

    interface SystemEvidenceRow {
        boolean getActualLift();
        boolean getQualifyingRelease();
        boolean getRepeatAlertRequested();
        int getPriorQualifyingCount();
        List<RecruitmentNoShowWaiverPenaltyEvidence> getPenalties();
    }

    interface SelectedRow {
        Long getNoShowRecordId();
        LocalDateTime getRecordedAt();
    }

    interface PersonalDataRow extends ReferenceRow, SelectedRow {
        Instant getCreatedAt();
        RecruitmentNoShowWaiverOutcome getOutcome();
        int getSelectedCount();
    }
}
