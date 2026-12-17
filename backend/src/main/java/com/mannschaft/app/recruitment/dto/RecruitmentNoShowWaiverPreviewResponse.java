package com.mannschaft.app.recruitment.dto;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;

public record RecruitmentNoShowWaiverPreviewResponse(
        int selectedCount,
        RecruitmentNoShowWaiverOutcome outcome,
        String previewFingerprint) {
}
