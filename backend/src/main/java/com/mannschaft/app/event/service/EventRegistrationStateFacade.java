package com.mannschaft.app.event.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.dto.RegistrationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class EventRegistrationStateFacade {

    private final EventScopeAccessGuard accessGuard;
    private final AccessControlService accessControlService;
    private final EventWriteFacade eventWrites;
    private final EventWriteTransaction writeTransaction;
    private final EventRegistrationService registrations;

    public RegistrationResponse approveRegistration(Long eventId, Long registrationId, Long userId) {
        var scope = authorizeRegistrationAdmin(eventId, userId);
        return writeTransaction.execute(scope, () -> registrations.approveRegistration(eventId, registrationId, userId));
    }

    public RegistrationResponse rejectRegistration(Long eventId, Long registrationId, Long userId) {
        var scope = authorizeRegistrationAdmin(eventId, userId);
        return writeTransaction.execute(scope, () -> registrations.rejectRegistration(eventId, registrationId, userId));
    }

    public RegistrationResponse cancelRegistration(Long eventId, Long registrationId, Long userId, String reason) {
        var scope = eventWrites.captureEvent(eventId);
        accessGuard.requireMemberByEventId(userId, eventId);
        eventWrites.requireLiveParent(scope);
        Long ownerId = registrations.findCancellableRegistrationOwner(eventId, registrationId);
        requireOwnerOrAdmin(ownerId, userId, scope);
        return writeTransaction.execute(scope, () -> registrations.cancelRegistration(eventId, registrationId, reason));
    }

    private ExpectedGeneration authorizeRegistrationAdmin(Long eventId, Long userId) {
        var scope = eventWrites.captureEvent(eventId);
        accessGuard.requireAdminByEventId(userId, eventId);
        eventWrites.requireLiveParent(scope);
        return scope;
    }

    /** ゲスト登録には利用者IDがないため、当該スコープの管理者またはシステム管理者のみ許可する。 */
    private void requireOwnerOrAdmin(Long ownerId, Long actorUserId, ExpectedGeneration scope) {
        if (ownerId != null && ownerId.equals(actorUserId)) {
            return;
        }
        if (actorUserId != null && (accessControlService.isSystemAdmin(actorUserId)
                || accessControlService.isAdminOrAbove(actorUserId, scope.id(), scope.kind().name()))) {
            return;
        }
        throw new BusinessException(CommonErrorCode.COMMON_002);
    }
}
