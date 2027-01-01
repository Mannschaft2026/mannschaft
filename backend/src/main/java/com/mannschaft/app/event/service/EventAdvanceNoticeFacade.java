package com.mannschaft.app.event.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.dto.AbsenceNoticeRequest;
import com.mannschaft.app.event.dto.AdvanceNoticeResponse;
import com.mannschaft.app.event.dto.LateNoticeRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** チームイベントの事前連絡を親スコープの論理削除と直列化する。 */
@Service
@RequiredArgsConstructor
public class EventAdvanceNoticeFacade {

    private final EventScopeAccessGuard accessGuard;
    private final EventWriteFacade eventWrites;
    private final EventWriteTransaction writeTransaction;
    private final EventRsvpService rsvp;

    public AdvanceNoticeResponse submitLateNotice(Long teamId, Long eventId, Long userId, LateNoticeRequest request) {
        var scope = authorize(teamId, eventId, userId);
        return writeTransaction.execute(scope, () -> rsvp.submitLateNotice(eventId, teamId, userId, request));
    }

    public AdvanceNoticeResponse submitAbsenceNotice(
            Long teamId, Long eventId, Long userId, AbsenceNoticeRequest request) {
        var scope = authorize(teamId, eventId, userId);
        return writeTransaction.execute(scope, () -> rsvp.submitAbsenceNotice(eventId, teamId, userId, request));
    }

    private ExpectedGeneration authorize(Long teamId, Long eventId, Long userId) {
        var scope = eventWrites.capture(EventScopeType.TEAM, teamId);
        accessGuard.requireScopeMember(userId, EventScopeType.TEAM, teamId, eventId);
        eventWrites.requireLiveParent(scope);
        return scope;
    }
}
