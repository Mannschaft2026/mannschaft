package com.mannschaft.app.recruitment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.gdpr.PersonalData;
import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPenaltyEvidence;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;

/** 確定した処分の判定結果を含む、免除操作1件の原本。 */
@Entity
@Table(name = "recruitment_no_show_waivers", indexes = {
        @Index(name = "idx_rnsw_scope_generation", columnList = "scope_type, scope_id, scope_closure_generation, id"),
        @Index(name = "idx_rnsw_target_history", columnList = "target_user_id, created_at, id"),
        @Index(name = "idx_rnsw_pair_actual_lift", columnList = "actor_user_id, target_user_id, actual_lift, created_at, id"),
        @Index(name = "idx_rnsw_pair_qualifying", columnList = "actor_user_id, target_user_id, qualifying_release, created_at, id")
})
@PersonalData(category = "recruitment_no_show_waivers")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecruitmentNoShowWaiverEntity extends UuidV7Entity {

    @Enumerated(EnumType.STRING)
    @Column(name = "scope_type", nullable = false, updatable = false,
            columnDefinition = "enum('TEAM','ORGANIZATION')")
    private RecruitmentScopeType scopeType;

    @Column(name = "scope_id", nullable = false, updatable = false)
    private Long scopeId;

    @Column(name = "scope_closure_generation", nullable = false, updatable = false)
    private long scopeClosureGeneration;

    @Column(name = "actor_user_id", nullable = false, updatable = false)
    private Long actorUserId;

    @Column(name = "target_user_id", nullable = false, updatable = false)
    private Long targetUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "reason", columnDefinition = "text")
    private String reason;

    @Column(name = "selected_count", nullable = false, updatable = false)
    private int selectedCount;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false, updatable = false)
    private RecruitmentNoShowWaiverOutcome outcome;

    @Column(name = "actual_lift", nullable = false, updatable = false)
    private boolean actualLift;

    @Column(name = "qualifying_release", nullable = false, updatable = false)
    private boolean qualifyingRelease;

    @Column(name = "repeat_alert_requested", nullable = false, updatable = false)
    private boolean repeatAlertRequested;

    @Column(name = "prior_qualifying_count", nullable = false, updatable = false)
    private int priorQualifyingCount;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "penalty_evidence", nullable = false, updatable = false, columnDefinition = "json")
    private List<RecruitmentNoShowWaiverPenaltyEvidence> penaltyEvidence;

    @Builder
    public RecruitmentNoShowWaiverEntity(
            RecruitmentScopeType scopeType, Long scopeId, long scopeClosureGeneration, Long actorUserId,
            Long targetUserId, Instant createdAt, String reason, int selectedCount, RecruitmentNoShowWaiverOutcome outcome,
            boolean actualLift, boolean qualifyingRelease, boolean repeatAlertRequested, int priorQualifyingCount,
            List<RecruitmentNoShowWaiverPenaltyEvidence> penaltyEvidence) {
        this.scopeType = scopeType;
        this.scopeId = scopeId;
        this.scopeClosureGeneration = scopeClosureGeneration;
        this.actorUserId = actorUserId;
        this.targetUserId = targetUserId;
        this.createdAt = createdAt;
        this.reason = reason;
        this.selectedCount = selectedCount;
        this.outcome = outcome;
        this.actualLift = actualLift;
        this.qualifyingRelease = qualifyingRelease;
        this.repeatAlertRequested = repeatAlertRequested;
        this.priorQualifyingCount = priorQualifyingCount;
        this.penaltyEvidence = List.copyOf(penaltyEvidence);
    }
}
