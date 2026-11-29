package com.mannschaft.app.recruitment.dto;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import io.swagger.v3.oas.annotations.media.Schema;

public record RecruitmentNoShowWaiverPenaltyEvidence(
        Long penaltyId,
        Long settingId,
        RecruitmentScopeType appliedScopeType,
        @Schema(types = {"integer", "null"}, format = "int64")
        Long appliedScopeId,
        RecruitmentScopeType triggerScopeType,
        Long triggerScopeId,
        int threshold,
        int windowDays,
        long countBefore,
        long countAfter,
        boolean lifted,
        boolean qualifying) {
}
