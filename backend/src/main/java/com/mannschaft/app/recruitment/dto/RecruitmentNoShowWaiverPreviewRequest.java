package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

public record RecruitmentNoShowWaiverPreviewRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = false)
        @JsonDeserialize(contentUsing = RecruitmentNoShowWaiverIdDeserializer.class)
        List<Long> selectedNoShowIds) {
}
