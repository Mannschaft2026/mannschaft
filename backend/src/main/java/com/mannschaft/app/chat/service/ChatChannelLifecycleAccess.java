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
                : captureGeneration(scope.lifecycleKind(), scope.lifecycleId());
    }

    long captureGeneration(ScopeLifecycleKind kind, Long scopeId) {
        return lifecycleLockService.readGeneration(kind, scopeId);
    }

    void requireParentPresent(ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound) {
        requireParentPresent(snapshot.scope(), notFound);
    }

    void requireParentPresent(ChatChannelMutationScope scope, ErrorCode notFound) {
        if (!isParentPresent(scope)) {
            throw new BusinessException(notFound);
        }
    }

    void requireParentPresent(ScopeLifecycleKind kind, Long scopeId, ErrorCode notFound) {
        if (!isParentPresent(kind, scopeId)) {
            throw new BusinessException(notFound);
        }
    }

    boolean isParentPresent(ChatChannelMutationScope.Snapshot snapshot) {
        return isParentPresent(snapshot.scope());
    }

    private boolean isParentPresent(ChatChannelMutationScope scope) {
        ScopeLifecycleKind kind = scope.lifecycleKind();
        return scope.hasValidParent() && (kind == null || isParentPresent(kind, scope.lifecycleId()));
    }

    private boolean isParentPresent(ScopeLifecycleKind kind, Long scopeId) {
        return (kind == ScopeLifecycleKind.TEAM
                ? teamLifecycleQuery.readCommittedState(scopeId)
                : organizationLifecycleQuery.readCommittedState(scopeId))
                .filter(state -> !state.deleted()).isPresent();
    }
}
