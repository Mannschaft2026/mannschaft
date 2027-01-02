package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/** 募集の管理設定を保存する取引に、認可時の親スコープを引き継ぐ。 */
@Component
@RequiredArgsConstructor
class RecruitmentSettingsWriteLifecycle {

    private final AccessControlService accessControlService;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    RecruitmentMutationScope authorize(RecruitmentScopeType type, Long scopeId, Long actorId) {
        ScopeLifecycleKind kind = RecruitmentMutationScope.lifecycleKind(type);
        long generation = kind == null ? 0L : locks.readGeneration(kind, scopeId);
        accessControlService.checkAdminOrAbove(actorId, scopeId, type.name());
        if (kind != null) {
            var parent = kind == ScopeLifecycleKind.TEAM
                    ? teams.readCommittedState(scopeId) : organizations.readCommittedState(scopeId);
            if (parent.filter(state -> !state.deleted()).isEmpty()) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        }
        return new RecruitmentMutationScope(type, scopeId, generation);
    }

    @Transactional
    <T> T execute(RecruitmentMutationScope scope, Supplier<T> save) {
        scope.lock(locks, CommonErrorCode.COMMON_002);
        return save.get();
    }
}
