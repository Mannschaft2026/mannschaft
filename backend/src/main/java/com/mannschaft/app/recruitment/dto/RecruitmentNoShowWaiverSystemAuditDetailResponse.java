package com.mannschaft.app.recruitment.dto;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RecruitmentNoShowWaiverSystemAuditDetailResponse(
        UUID operationId,
        Instant createdAt,
        RecruitmentScopeType scopeType,
        Long scopeId,
        int selectedCount,
        RecruitmentNoShowWaiverOutcome outcome,
        List<RecruitmentNoShowWaiverSelectedRecord> selectedNoShows,
        @Schema(types = {"string", "null"})
        String reason,
        boolean reasonErased,
        Long actorUserId,
        Long targetUserId,
        boolean actualLift,
        boolean qualifyingRelease,
        boolean repeatAlertRequested,
        @Schema(description = "反復判定の条件を満たした、同じ操作者・対象者間の過去の免除回数。最大3回まで数え、今回の免除が条件を満たす場合に記録する。")
        int priorQualifyingCount,
        List<RecruitmentNoShowWaiverPenaltyEvidence> penalties) {
}
