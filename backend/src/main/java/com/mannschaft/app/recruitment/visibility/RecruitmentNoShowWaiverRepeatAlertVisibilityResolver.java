package com.mannschaft.app.recruitment.visibility;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.ContentVisibilityResolver;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReferenceQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/** 運営の反復通知は、反復通知要求のある確定操作を現役のSYSTEM_ADMINにだけ配信する。 */
@Component
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverRepeatAlertVisibilityResolver implements ContentVisibilityResolver<Enum<?>> {

    private final AccessControlService accessControlService;
    private final RecruitmentNoShowWaiverReferenceQuery referenceQuery;

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.RECRUITMENT_WAIVER_REPEAT_ALERT;
    }

    @Override
    public boolean canView(Long contentId, Long viewerUserId) {
        return contentId != null && filterAccessible(List.of(contentId), viewerUserId).contains(contentId);
    }

    @Override
    public Set<Long> filterAccessible(Collection<Long> contentIds, Long viewerUserId) {
        if (contentIds == null || contentIds.isEmpty() || !isEligibleViewer(viewerUserId)) {
            return Set.of();
        }
        return referenceQuery.findRequestedRepeatAlertReferences(contentIds).keySet();
    }

    @Override
    public boolean canViewWaiverNotificationSource(Long contentId, Long viewerUserId,
                                                   String scopeType, Long scopeId, String actionUrl) {
        if (contentId == null || !isEligibleViewer(viewerUserId)) {
            return false;
        }
        var reference = referenceQuery.findRequestedRepeatAlertReferences(List.of(contentId)).get(contentId);
        return reference != null && "SYSTEM".equals(scopeType) && scopeId == null
                && RecruitmentNoShowWaiverNotificationLinks.system(reference.operationId()).equals(actionUrl);
    }

    private boolean isEligibleViewer(Long viewerUserId) {
        return viewerUserId != null && accessControlService.isSystemAdmin(viewerUserId);
    }
}
