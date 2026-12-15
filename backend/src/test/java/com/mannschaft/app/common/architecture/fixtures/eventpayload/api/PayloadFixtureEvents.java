package com.mannschaft.app.common.architecture.fixtures.eventpayload.api;

import com.mannschaft.app.common.event.DomainEvent;
import com.mannschaft.app.common.event.ReliableEvent;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** DomainEventPayloadGuardConditionTest 専用の実コンパイル検体。 */
public final class PayloadFixtureEvents {
    private PayloadFixtureEvents() { }
    public interface TransitiveReliable extends ReliableEvent { }
    public record TransitiveReliableEvent(Long contractId, Long organizationId, LocalDateTime occurredAt) implements TransitiveReliable { }
    public record ValidReliableEvent(Long contractId, UUID operationId, Long organizationId, ScopeKind scopeKind, LocalDateTime occurredAt, boolean replay) implements ReliableEvent { }
    public record InstantTimestampEvent(Long organizationId, Instant occurredAtInstant) implements ReliableEvent {
        @Override public LocalDateTime occurredAt() { return LocalDateTime.ofInstant(occurredAtInstant, ZoneOffset.UTC); }
    }
    public record UnrelatedInstantEvent(Long organizationId, LocalDateTime occurredAt, Instant expiresAt)
            implements ReliableEvent { }
    public enum ScopeKind { TEAM }
    public record StringAndTokenEvent(Long contractId, Long organizationId, String displayName, UUID resumeToken, LocalDateTime occurredAt) implements ReliableEvent { }
    public static class ReliableBase implements ReliableEvent {
        protected Long organizationId;
        protected String displayName;
        @Override public LocalDateTime occurredAt() { return LocalDateTime.of(2026, 1, 1, 0, 0); }
    }
    public static final class InheritedFieldEvent extends ReliableBase { }
    public record CollectionAndUnknownEvent(Long organizationId, List<Long> ids, UUID[] recipientIds, Money amount, LocalDateTime occurredAt) implements ReliableEvent { }
    public record MissingScopeAndOccurredAtEvent(Long contractId) implements ReliableEvent {
        @Override public LocalDateTime occurredAt() { return LocalDateTime.of(2026, 1, 1, 0, 0); }
    }
    /** 同名 field を持つ system 例外も型検査を通過しなければならない検体。 */
    public record ExceptionKindAsStringEvent(String kind) { }
    public record ApiTenantScopeMissingEvent(Long contractId, LocalDateTime occurredAt) { }
    public record ApiDomainInvoicePaid(Long organizationId, String body) implements DomainEvent {
        @Override public LocalDateTime occurredAt() { return LocalDateTime.of(2026, 1, 1, 0, 0); }
    }
    public static final class ApiScopedEventClass implements DomainEvent {
        private final Long organizationId;
        public ApiScopedEventClass(Long organizationId) { this.organizationId = organizationId; }
        @Override public LocalDateTime occurredAt() { return LocalDateTime.of(2026, 1, 1, 0, 0); }
    }
    public abstract static class AbstractApiPayloadBase implements DomainEvent {
        protected final Long organizationId = 1L;
        protected final String body = "danger";
        @Override public LocalDateTime occurredAt() { return LocalDateTime.of(2026, 1, 1, 0, 0); }
    }
    public static final class ApiInheritedPayloadEvent extends AbstractApiPayloadBase { }
    public record MisnamedIdentifierEvent(Long organizationId, Long amount, UUID correlation,
                                         LocalDateTime occurredAt) implements ReliableEvent { }
    public record Money(long yen) { }
    public static final class ApiEvents {
        private ApiEvents() { }
        public record NestedApiEvent(Long contractId, Long organizationId, LocalDateTime occurredAt) { }
    }
}
