package com.mannschaft.app.facility.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 施設管理の既存認可を、保存時に照合する親スコープの削除世代に結び付ける。 */
@Service
@RequiredArgsConstructor
public class FacilityAdminAccessGuard {

    private final FacilityAccessGuard accessGuard;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;

    public AuthorizedScope requireScopeAdmin(String scopeType, Long scopeId, Long userId) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(scopeType);
        long generation = scopeLifecycleLockService.readGeneration(kind, scopeId);
        accessGuard.requireScopeAdmin(scopeType, scopeId, userId);
        return requireActiveScope(kind, scopeId, generation);
    }

    public AuthorizedFacility requireFacilityAdmin(String scopeType, Long scopeId, Long facilityId, Long userId) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(scopeType);
        long generation = scopeLifecycleLockService.readGeneration(kind, scopeId);
        // 施設IDの存在・越境に対する既存404を優先する。
        accessGuard.requireFacilityAdmin(scopeType, scopeId, facilityId, userId);
        return new AuthorizedFacility(requireActiveScope(kind, scopeId, generation), facilityId);
    }

    private AuthorizedScope requireActiveScope(ScopeLifecycleKind kind, Long scopeId, long generation) {
        Optional<ScopeClosureState> state = switch (kind) {
            case TEAM -> teamLifecycleQuery.readCommittedState(scopeId);
            case ORGANIZATION -> organizationLifecycleQuery.readCommittedState(scopeId);
        };
        if (state.filter(scope -> !scope.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return new AuthorizedScope(kind, scopeId, generation);
    }

    public record AuthorizedScope(ScopeLifecycleKind kind, Long id, long generation) {
        public void lock(ScopeLifecycleLockService lockService) {
            lockService.lockAndCheckGeneration(kind, id, generation, CommonErrorCode.COMMON_002);
        }
    }

    public record AuthorizedFacility(AuthorizedScope scope, Long facilityId) {
    }
}
