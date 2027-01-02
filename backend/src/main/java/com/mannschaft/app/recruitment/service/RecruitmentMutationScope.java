package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentScopeType;

import java.util.Objects;

/** 認可の対象と、その認可より前に取得した親スコープの論理削除世代。 */
public record RecruitmentMutationScope(RecruitmentScopeType type, Long id, long generation) {

    static ScopeLifecycleKind lifecycleKind(RecruitmentScopeType type) {
        if (type == RecruitmentScopeType.TEAM) {
            return ScopeLifecycleKind.TEAM;
        }
        if (type == RecruitmentScopeType.ORGANIZATION) {
            return ScopeLifecycleKind.ORGANIZATION;
        }
        return null;
    }

    void lock(ScopeLifecycleLockService locks, ErrorCode rejectionCode) {
        ScopeLifecycleKind kind = lifecycleKind(type);
        if (kind != null) {
            locks.lockAndCheckGeneration(kind, id, generation, rejectionCode);
        }
    }

    void checkTarget(RecruitmentScopeType actualType, Long actualId, RecruitmentErrorCode notFound) {
        if (type != actualType || !Objects.equals(id, actualId)) {
            throw new BusinessException(notFound);
        }
    }
}
