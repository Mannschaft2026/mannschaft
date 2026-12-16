package com.mannschaft.app.recruitment.dto;

import java.time.Instant;

public record RecruitmentNoShowWaiverCandidateResponse(
        Long noShowRecordId,
        Instant recordedAt) {
}
