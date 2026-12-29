package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 認可境界が保持する削除世代と、親ドメインのPRIMARY生存状態を扱う。 */
@Component
@RequiredArgsConstructor
class ChatChannelLifecycleAccess {

    private final ScopeLifecycleLockService lifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;

    ChatChannelMutationScope.Snapshot capture(ChatChannelEntity channel) {
        ChatChannelMutationScope scope = ChatChannelMutationScope.of(channel);
        return new ChatChannelMutationScope.Snapshot(channel.getId(), scope, captureGeneration(scope));
    }

    long captureGeneration(ChatChannelMutationScope scope) {
        return scope.lifecycleKind() == null || !scope.hasValidParent() ? 0L
                : lifecycleLockService.readGeneration(scope.lifecycleKind(), scope.lifecycleId());
    }

    void requireParentPresent(ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound) {
        requireParentPresent(snapshot.scope(), notFound);
    }

    void requireParentPresent(ChatChannelMutationScope scope, ErrorCode notFound) {
        if (!scope.hasValidParent()) {
            throw new BusinessException(notFound);
        }
        if (scope.lifecycleKind() != null) {
            boolean alive = (scope.lifecycleKind() == ScopeLifecycleKind.TEAM
                    ? teamLifecycleQuery.readCommittedState(scope.lifecycleId())
                    : organizationLifecycleQuery.readCommittedState(scope.lifecycleId()))
                    .filter(state -> !state.deleted()).isPresent();
            if (!alive) {
                throw new BusinessException(notFound);
            }
        }
    }
}
