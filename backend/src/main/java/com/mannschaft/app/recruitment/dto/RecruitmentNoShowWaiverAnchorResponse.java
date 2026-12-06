package com.mannschaft.app.recruitment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

public record RecruitmentNoShowWaiverAnchorResponse(
        Long anchorRecordId,
        Instant recordedAt,
        @Schema(types = {"string", "null"})
        String targetDisplayName) {
}
