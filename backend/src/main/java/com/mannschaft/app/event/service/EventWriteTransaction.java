package com.mannschaft.app.event.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.EventErrorCode;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class EventWriteTransaction {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    ExpectedGeneration capture(EventScopeType type, Long scopeId) {
        var kind = ScopeLifecycleKind.valueOf(type.name());
        return new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), EventErrorCode.EVENT_NOT_FOUND);
    }

    void requireLiveParent(ExpectedGeneration scope) {
        var parent = switch (scope.kind()) {
            case TEAM -> teams.readCommittedState(scope.id());
            case ORGANIZATION -> organizations.readCommittedState(scope.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(scope.rejectionCode());
        }
    }

    @Transactional
    <T> T execute(ExpectedGeneration scope, Supplier<T> write) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return write.get();
    }
}
