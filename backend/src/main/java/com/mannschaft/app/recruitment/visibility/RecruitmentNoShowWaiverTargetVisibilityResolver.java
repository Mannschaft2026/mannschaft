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

/** 選択欠席IDを参照する確定操作の、現役の対象本人だけが結果通知を受信できる。 */
@Component
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverTargetVisibilityResolver implements ContentVisibilityResolver<Enum<?>> {

    private final AccessControlService accessControlService;
    private final RecruitmentNoShowWaiverReferenceQuery referenceQuery;

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.RECRUITMENT_WAIVER_RESULT;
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
        return referenceQuery.findTargetResultReferences(viewerUserId, contentIds).keySet();
    }

    @Override
    public boolean canViewWaiverNotificationSource(Long contentId, Long viewerUserId,
                                                   String scopeType, Long scopeId, String actionUrl) {
        if (contentId == null || !isEligibleViewer(viewerUserId)) {
            return false;
        }
        var reference = referenceQuery.findTargetResultReferences(viewerUserId, List.of(contentId)).get(contentId);
        return reference != null && reference.scopeType().name().equals(scopeType)
                && reference.scopeId().equals(scopeId)
                && RecruitmentNoShowWaiverNotificationLinks.target(reference.operationId()).equals(actionUrl);
    }

    private boolean isEligibleViewer(Long viewerUserId) {
        return viewerUserId != null && accessControlService.isActiveUser(viewerUserId);
    }
}
