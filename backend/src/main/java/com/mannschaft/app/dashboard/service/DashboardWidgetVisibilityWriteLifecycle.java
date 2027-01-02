package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class DashboardWidgetVisibilityWriteLifecycle {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    ExpectedGeneration capture(ScopeLifecycleKind kind, Long id) {
        return new ExpectedGeneration(kind, id, locks.readGeneration(kind, id),
                kind == ScopeLifecycleKind.TEAM ? TeamErrorCode.TEAM_001 : OrgErrorCode.ORG_001);
    }

    void requireLiveParent(ExpectedGeneration scope) {
        var state = scope.kind() == ScopeLifecycleKind.TEAM ? teams.readCommittedState(scope.id())
                : organizations.readCommittedState(scope.id());
        if (state.filter(parent -> !parent.deleted()).isEmpty()) {
            throw new BusinessException(scope.rejectionCode());
        }
    }

    @Transactional
    <T> T execute(ExpectedGeneration scope, Supplier<T> write) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return write.get();
    }
}
