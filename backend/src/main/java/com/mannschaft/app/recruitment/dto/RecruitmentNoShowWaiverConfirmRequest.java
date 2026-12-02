package com.mannschaft.app.recruitment.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

public record RecruitmentNoShowWaiverConfirmRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = false)
        @JsonDeserialize(contentUsing = RecruitmentNoShowWaiverIdDeserializer.class)
        List<Long> selectedNoShowIds,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = false,
                description = "前後の空白を除いて150文字以上4096文字以内の JSON 文字列。文字数は Unicode コードポイントで数える。")
        @JsonDeserialize(using = RecruitmentNoShowWaiverTextDeserializer.class)
        String reason,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = false, pattern = "[0-9a-f]{64}")
        @JsonDeserialize(using = RecruitmentNoShowWaiverTextDeserializer.class)
        String previewFingerprint) {
}
