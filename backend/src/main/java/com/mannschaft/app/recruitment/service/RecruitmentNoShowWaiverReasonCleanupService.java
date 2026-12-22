package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverReasonCleanupService {

    private final RecruitmentNoShowWaiverRepository repository;

    /** スコープの所有側が、コミット済みの削除世代を渡す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public int eraseBeforeClosureGeneration(
            RecruitmentScopeType scopeType, Long scopeId, long deletionGeneration) {
        requireManagedScope(scopeType);
        if (scopeId == null || scopeId <= 0 || deletionGeneration <= 0) {
            throw new IllegalArgumentException("A positive scope ID and deletion generation are required");
        }
        return repository.eraseReasonsBefore(scopeType, scopeId, deletionGeneration);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public List<Long> findRecordedScopeIdsAfter(RecruitmentScopeType scopeType, long afterScopeId, int pageSize) {
        requireManagedScope(scopeType);
        if (afterScopeId < 0 || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("Use a nonnegative cursor and page size between 1 and 100");
        }
        return repository.findRecordedScopeIdsAfter(scopeType, afterScopeId, Limit.of(pageSize));
    }

    private static void requireManagedScope(RecruitmentScopeType scopeType) {
        if (scopeType != RecruitmentScopeType.TEAM && scopeType != RecruitmentScopeType.ORGANIZATION) {
            throw new IllegalArgumentException("A team or organization scope is required");
        }
    }
}
