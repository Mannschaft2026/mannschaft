package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository.NotificationReferenceRow;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository.ReferenceRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverReferenceQuery {

    private final RecruitmentNoShowWaiverRepository repository;

    // コミット直後の参照を PRIMARY から読む。AFTER_COMMIT リスナーからの呼び出しも含む。
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Map<Long, RecruitmentNoShowWaiverReference> findTargetResultReferences(
            Long targetUserId, Collection<Long> sourceNoShowRecordIds) {
        if (sourceNoShowRecordIds.isEmpty()) {
            return Map.of();
        }
        return toReferences(repository.findTargetNotificationReferences(targetUserId, sourceNoShowRecordIds));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Map<Long, RecruitmentNoShowWaiverReference> findRequestedRepeatAlertReferences(
            Collection<Long> sourceNoShowRecordIds) {
        if (sourceNoShowRecordIds.isEmpty()) {
            return Map.of();
        }
        return toReferences(repository.findRepeatNotificationReferences(sourceNoShowRecordIds));
    }

    private Map<Long, RecruitmentNoShowWaiverReference> toReferences(List<NotificationReferenceRow> rows) {
        return rows.stream().collect(Collectors.toUnmodifiableMap(
                NotificationReferenceRow::getNoShowRecordId, RecruitmentNoShowWaiverReferenceQuery::toReference));
    }

    static RecruitmentNoShowWaiverReference toReference(ReferenceRow row) {
        return new RecruitmentNoShowWaiverReference(row.getOperationId(), row.getScopeType(), row.getScopeId());
    }
}
