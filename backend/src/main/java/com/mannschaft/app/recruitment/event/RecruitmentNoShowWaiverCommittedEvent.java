package com.mannschaft.app.recruitment.event;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import java.util.UUID;

public record RecruitmentNoShowWaiverCommittedEvent(
        UUID operationId,
        Long targetUserId,
        RecruitmentScopeType scopeType,
        Long scopeId,
        Long sourceNoShowRecordId,
        String actorDisplayName,
        RecruitmentNoShowWaiverOutcome outcome,
        boolean repeatAlertRequested) {
}
