package com.mannschaft.app.recruitment.dto;

import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import java.util.UUID;

public record RecruitmentNoShowWaiverResponse(
        UUID operationId,
        int selectedCount,
        RecruitmentNoShowWaiverOutcome outcome) {
}
