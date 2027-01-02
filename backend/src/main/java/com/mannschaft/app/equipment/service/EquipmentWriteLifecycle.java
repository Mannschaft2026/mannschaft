package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.equipment.EquipmentErrorCode;
import com.mannschaft.app.equipment.EquipmentScopeType;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/** 備品の認可から保存までに親が論理削除されたことを検知する。 */
@Component
@RequiredArgsConstructor
public class EquipmentWriteLifecycle {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    Snapshot capture(EquipmentScopeType type, Long scopeId) {
        ScopeLifecycleKind kind = switch (type) {
            case TEAM -> ScopeLifecycleKind.TEAM;
            case ORGANIZATION -> ScopeLifecycleKind.ORGANIZATION;
        };
        return new Snapshot(kind, scopeId, locks.readGeneration(kind, scopeId));
    }

    void requireLiveParent(Snapshot snapshot) {
        var state = snapshot.kind() == ScopeLifecycleKind.TEAM
                ? teams.readCommittedState(snapshot.scopeId())
                : organizations.readCommittedState(snapshot.scopeId());
        if (state.filter(scope -> !scope.deleted()).isEmpty()) {
            throw new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND);
        }
    }

    /** 親の共通ロックを先に取ってから、従来の備品行ロックと保存を実行する。 */
    @Transactional
    <T> T execute(Snapshot snapshot, Supplier<T> operation) {
        locks.lockAndCheckGeneration(snapshot.kind(), snapshot.scopeId(), snapshot.generation(),
                EquipmentErrorCode.ITEM_NOT_FOUND);
        return operation.get();
    }

    record Snapshot(ScopeLifecycleKind kind, Long scopeId, long generation) {
    }
}
