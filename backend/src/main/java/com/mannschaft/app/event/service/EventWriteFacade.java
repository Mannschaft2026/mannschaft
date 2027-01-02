package com.mannschaft.app.event.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.EventErrorCode;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.dto.CreateEventRequest;
import com.mannschaft.app.event.dto.DismissalRequest;
import com.mannschaft.app.event.dto.CreateRegistrationRequest;
import com.mannschaft.app.event.dto.EventDetailResponse;
import com.mannschaft.app.event.dto.EventRsvpRequest;
import com.mannschaft.app.event.dto.EventRsvpResponseDto;
import com.mannschaft.app.event.dto.RollCallEntryRequest;
import com.mannschaft.app.event.dto.RollCallSessionRequest;
import com.mannschaft.app.event.dto.RollCallSessionResponse;
import com.mannschaft.app.event.dto.RegistrationResponse;
import com.mannschaft.app.event.dto.UpdateEventRequest;
import com.mannschaft.app.event.dto.CreateTicketTypeRequest;
import com.mannschaft.app.event.dto.TicketResponse;
import com.mannschaft.app.event.dto.TicketTypeResponse;
import com.mannschaft.app.event.dto.UpdateTicketTypeRequest;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** スコープの認可と生存確認を保存トランザクションの外で行う。 */
@Service
@RequiredArgsConstructor
public class EventWriteFacade {

    public enum Transition {
        PUBLISH, OPEN_REGISTRATION, CLOSE_REGISTRATION, CANCEL
    }

    private final EventScopeAccessGuard accessGuard;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final EventTicketTypeService ticketTypes;
    private final EventTicketService tickets;
    private final EventWriteTransaction writeTransaction;
    private final EventRollCallService rollCalls;
    private final EventDismissalService dismissals;
    private final EventService events;
    private final EventRegistrationService registrations;
    private final EventRsvpService rsvp;

    ExpectedGeneration captureTeam(Long teamId) {
        return capture(EventScopeType.TEAM, teamId);
    }

    /** 作成のスコープ管理権限は Controller のメソッドセキュリティで確認済み。 */
    public EventDetailResponse create(EventScopeType type, Long scopeId, Long userId, CreateEventRequest request) {
        ExpectedGeneration scope = capture(type, scopeId);
        // メソッド認可から世代取得までの削除も、取得後の生存確認で拒否する。
        requireLiveParent(scope);
        return writeTransaction.execute(scope, () -> events.createEvent(type, scopeId, userId, request));
    }

    public RollCallSessionResponse submitRollCall(
            Long teamId, Long eventId, Long operatorUserId, RollCallSessionRequest request) {
        var scope = authorizeWrite(EventScopeType.TEAM, teamId, eventId, operatorUserId);
        return writeTransaction.execute(scope, () -> rollCalls.submitRollCall(eventId, teamId, operatorUserId, request));
    }

    public void patchRollCall(Long teamId, Long eventId, Long userId, Long operatorUserId, RollCallEntryRequest entry) {
        var scope = authorizeWrite(EventScopeType.TEAM, teamId, eventId, operatorUserId);
        writeTransaction.execute(scope, () -> {
            rollCalls.patchRollCallEntry(eventId, userId, entry, operatorUserId);
            return null;
        });
    }

    public void sendDismissal(Long teamId, Long eventId, Long operatorUserId, DismissalRequest request) {
        var scope = authorizeWrite(EventScopeType.TEAM, teamId, eventId, operatorUserId);
        writeTransaction.execute(scope, () -> {
            dismissals.sendDismissalNotification(eventId, teamId, operatorUserId, request);
            return null;
        });
    }

    public EventDetailResponse update(EventScopeType type, Long scopeId, Long eventId, Long userId,
            UpdateEventRequest request) {
        ExpectedGeneration scope = authorizeWrite(type, scopeId, eventId, userId);
        return writeTransaction.execute(scope, () -> events.updateEvent(eventId, request));
    }

    public EventDetailResponse transition(EventScopeType type, Long scopeId, Long eventId, Long userId,
            Transition transition) {
        ExpectedGeneration scope = authorizeWrite(type, scopeId, eventId, userId);
        return writeTransaction.execute(scope, () -> switch (transition) {
            case PUBLISH -> events.publishEvent(eventId);
            case OPEN_REGISTRATION -> events.openRegistration(eventId);
            case CLOSE_REGISTRATION -> events.closeRegistration(eventId);
            case CANCEL -> events.cancelEvent(eventId);
        });
    }

    public void delete(EventScopeType type, Long scopeId, Long eventId, Long userId) {
        ExpectedGeneration scope = authorizeWrite(type, scopeId, eventId, userId);
        writeTransaction.execute(scope, () -> {
            events.deleteEvent(eventId);
            return null;
        });
    }

    /** スコープをURLに持たない会員参加登録は、イベント自身の変更されない所属を使う。 */
    public RegistrationResponse createMemberRegistration(Long eventId, Long userId, CreateRegistrationRequest request) {
        var event = events.findEventOrThrow(eventId);
        var scope = capture(event.getScopeType(), event.getScopeId());
        accessGuard.requireMemberByEventId(userId, eventId);
        requireLiveParent(scope);
        return writeTransaction.execute(scope, () -> registrations.createRegistration(eventId, userId, request));
    }

    public EventRsvpResponseDto submitRsvp(EventScopeType type, Long scopeId, Long eventId, Long userId,
            EventRsvpRequest request) {
        var scope = authorizeMemberWrite(type, scopeId, eventId, userId);
        return writeTransaction.execute(scope, () -> rsvp.submitRsvp(eventId, userId, request));
    }

    public EventRsvpResponseDto updateRsvp(EventScopeType type, Long scopeId, Long eventId, Long userId,
            EventRsvpRequest request) {
        var scope = authorizeMemberWrite(type, scopeId, eventId, userId);
        return writeTransaction.execute(scope, () -> rsvp.updateRsvp(eventId, userId, request));
    }

    private ExpectedGeneration authorizeMemberWrite(EventScopeType type, Long scopeId, Long eventId, Long userId) {
        var scope = capture(type, scopeId);
        accessGuard.requireScopeMember(userId, type, scopeId, eventId);
        requireLiveParent(scope);
        return scope;
    }

    private ExpectedGeneration authorizeWrite(EventScopeType type, Long scopeId, Long eventId, Long userId) {
        ExpectedGeneration scope = capture(type, scopeId);
        accessGuard.requireScopeAdmin(userId, type, scopeId, eventId);
        requireLiveParent(scope);
        return scope;
    }

    public TicketTypeResponse createTicketType(Long eventId, Long userId, CreateTicketTypeRequest request) {
        var scope = authorizeTicketWrite(eventId, userId);
        return writeTransaction.execute(scope, () -> ticketTypes.createTicketType(eventId, request));
    }

    public TicketTypeResponse updateTicketType(
            Long eventId, Long ticketTypeId, Long userId, UpdateTicketTypeRequest request) {
        var scope = authorizeTicketWrite(eventId, userId);
        return writeTransaction.execute(scope, () -> ticketTypes.updateTicketType(eventId, ticketTypeId, request));
    }

    public TicketResponse cancelTicket(Long eventId, Long ticketId, Long userId) {
        var scope = authorizeTicketWrite(eventId, userId);
        return writeTransaction.execute(scope, () -> tickets.cancelTicket(eventId, ticketId));
    }

    private ExpectedGeneration authorizeTicketWrite(Long eventId, Long userId) {
        var event = events.findEventOrThrow(eventId);
        var scope = capture(event.getScopeType(), event.getScopeId());
        accessGuard.requireAdminByEventId(userId, eventId);
        requireLiveParent(scope);
        return scope;
    }

    private ExpectedGeneration capture(EventScopeType type, Long scopeId) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(type.name());
        return new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), EventErrorCode.EVENT_NOT_FOUND);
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

    ExpectedGeneration captureEvent(Long eventId) {
        var event = events.findEventOrThrow(eventId);
        return capture(event.getScopeType(), event.getScopeId());
    }
}
