package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import java.util.UUID;

public record RecruitmentNoShowWaiverReference(
        UUID operationId,
        RecruitmentScopeType scopeType,
        Long scopeId) {
}
