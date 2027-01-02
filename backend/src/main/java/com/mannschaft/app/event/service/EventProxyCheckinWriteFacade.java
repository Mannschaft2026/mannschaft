package com.mannschaft.app.event.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.CheckinType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class EventProxyCheckinWriteFacade {

    private final EventWriteFacade eventWrites;
    private final EventWriteTransaction transaction;
    private final EventDelegationService delegations;

    public ExpectedGeneration captureScope(Long eventId) {
        return eventWrites.captureEvent(eventId);
    }

    public CheckinResult checkin(
            ExpectedGeneration scope, Long eventId, UUID delegationId, Long actorId, boolean isAdmin) {
        delegations.requireProxyCheckinActor(eventId, delegationId, actorId, isAdmin);
        eventWrites.requireLiveParent(scope);
        return transaction.execute(scope, () -> {
            var saved = delegations.proxyCheckin(eventId, delegationId, actorId, isAdmin);
            return new CheckinResult(saved.getId(), saved.getCheckinType(), saved.getCheckedInAt().toInstant(ZoneOffset.UTC));
        });
    }

    public record CheckinResult(Long id, CheckinType type, Instant checkedInAt) {}
}
