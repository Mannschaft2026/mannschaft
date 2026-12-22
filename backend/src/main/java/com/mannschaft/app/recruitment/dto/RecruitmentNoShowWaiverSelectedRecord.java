package com.mannschaft.app.recruitment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

public record RecruitmentNoShowWaiverSelectedRecord(
        Long noShowRecordId,
        @Schema(types = {"string", "null"}, format = "date-time")
        Instant recordedAt) {
}
