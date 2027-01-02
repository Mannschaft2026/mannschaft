package com.mannschaft.app.event.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.dto.CreateInviteTokenRequest;
import com.mannschaft.app.event.dto.InviteTokenIssuedResponse;
import com.mannschaft.app.event.dto.InviteTokenResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** イベント管理者による招待操作と親スコープの削除を直列化する。 */
@Service
@RequiredArgsConstructor
public class EventInviteAdminWriteFacade {

    private final EventScopeAccessGuard accessGuard;
    private final EventWriteFacade events;
    private final EventWriteTransaction transaction;
    private final EventInviteTokenService invitations;

    public InviteTokenIssuedResponse create(Long userId, Long eventId, CreateInviteTokenRequest request) {
        ExpectedGeneration scope = authorize(userId, eventId);
        return transaction.execute(scope, () -> invitations.createToken(eventId, userId, request));
    }

    public InviteTokenResponse deactivate(Long userId, Long eventId, Long tokenId) {
        ExpectedGeneration scope = authorize(userId, eventId);
        return transaction.execute(scope, () -> invitations.deactivateToken(eventId, tokenId));
    }

    private ExpectedGeneration authorize(Long userId, Long eventId) {
        ExpectedGeneration scope = events.captureEvent(eventId);
        accessGuard.requireAdminByEventId(userId, eventId);
        events.requireLiveParent(scope);
        return scope;
    }
}
