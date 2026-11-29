package com.mannschaft.app.recruitment.dto;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RecruitmentNoShowWaiverTargetDetailResponse(
        UUID operationId,
        Instant createdAt,
        RecruitmentScopeType scopeType,
        Long scopeId,
        int selectedCount,
        RecruitmentNoShowWaiverOutcome outcome,
        List<RecruitmentNoShowWaiverSelectedRecord> selectedNoShows,
        @Schema(types = {"string", "null"})
        String reason,
        boolean reasonErased) {
}
