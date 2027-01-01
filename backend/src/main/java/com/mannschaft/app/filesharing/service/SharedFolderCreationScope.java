package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/** フォルダ作成の認可をまたいで、親の論理削除世代と生存を確認する。 */
@Component
@RequiredArgsConstructor
public class SharedFolderCreationScope {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    Optional<ExpectedGeneration> capture(FileScopeType type, Long scopeId) {
        ScopeLifecycleKind kind = switch (type) {
            case TEAM -> ScopeLifecycleKind.TEAM;
            case ORGANIZATION -> ScopeLifecycleKind.ORGANIZATION;
            case PERSONAL, TOURNAMENT, TOURNAMENT_DIVISION -> null;
        };
        if (kind == null) {
            return Optional.empty();
        }
        return Optional.of(new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId),
                FileSharingErrorCode.FOLDER_NOT_FOUND));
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
}
