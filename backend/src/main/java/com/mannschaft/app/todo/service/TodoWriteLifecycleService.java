package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.todo.TodoScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** TODO書込の認可前世代・認可後PRIMARY照会。必ず業務TXの外から呼ぶ。認可は呼出元が行う。 */
@Service
@RequiredArgsConstructor
public class TodoWriteLifecycleService {
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    /** 認可より前に読み、拒否時にはロック行を作らない。 */
    public TodoMutationScope readGeneration(TodoScopeType type, Long id) {
        return readGeneration(type, id, CommonErrorCode.COMMON_002);
    }

    /** 担当者経由の404秘匿を保ったまま世代を渡す。 */
    public TodoMutationScope readGeneration(TodoScopeType type, Long id, ErrorCode rejectionCode) {
        long generation = type == TodoScopeType.PERSONAL ? 0L
                : locks.readGeneration(ScopeLifecycleKind.valueOf(type.name()), id);
        return new TodoMutationScope(type, id, generation, rejectionCode);
    }

    /** 既存認可の後・保存TX前にPRIMARYで現在の削除状態を確認する。 */
    public void requireLiveScope(TodoMutationScope scope, ErrorCode rejectionCode) {
        if (scope.scopeType() == TodoScopeType.PERSONAL) {
            return;
        }
        boolean alive = (scope.scopeType() == TodoScopeType.TEAM
                ? teams.readCommittedState(scope.scopeId()) : organizations.readCommittedState(scope.scopeId()))
                .filter(state -> !state.deleted()).isPresent();
        if (!alive) {
            throw new BusinessException(rejectionCode);
        }
    }
}
