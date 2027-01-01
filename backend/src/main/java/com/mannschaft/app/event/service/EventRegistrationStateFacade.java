package com.mannschaft.app.event.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.dto.RegistrationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class EventRegistrationStateFacade {

    private final EventScopeAccessGuard accessGuard;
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
        // ゲスト登録には利用者IDがないため、本人以外は既存のイベント管理者認可を通す。
        if (ownerId == null || !ownerId.equals(userId)) {
            accessGuard.requireAdminByEventId(userId, eventId);
        }
        return writeTransaction.execute(scope, () -> registrations.cancelRegistration(eventId, registrationId, reason));
    }

    private ExpectedGeneration authorizeRegistrationAdmin(Long eventId, Long userId) {
        var scope = eventWrites.captureEvent(eventId);
        accessGuard.requireAdminByEventId(userId, eventId);
        eventWrites.requireLiveParent(scope);
        return scope;
    }
}
