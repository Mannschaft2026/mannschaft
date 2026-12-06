package com.mannschaft.app.recruitment.event;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import java.time.Instant;
import java.util.UUID;

public record RecruitmentNoShowWaiverAuditRequestedEvent(
        UUID operationId,
        Long actorUserId,
        Long targetUserId,
        RecruitmentScopeType scopeType,
        Long scopeId,
        Instant createdAt,
        int selectedCount,
        RecruitmentNoShowWaiverOutcome outcome) {
}
