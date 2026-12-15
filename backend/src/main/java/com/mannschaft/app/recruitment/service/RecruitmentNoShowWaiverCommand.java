package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import java.util.List;

public record RecruitmentNoShowWaiverCommand(
        Long actorUserId,
        RecruitmentScopeType scopeType,
        Long scopeId,
        Long anchorRecordId,
        List<Long> selectedNoShowIds,
        String reason,
        String previewFingerprint,
        String actorDisplayName) {
}
