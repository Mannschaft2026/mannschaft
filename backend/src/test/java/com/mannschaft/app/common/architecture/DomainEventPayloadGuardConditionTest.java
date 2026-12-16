package com.mannschaft.app.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.common.architecture.DomainEventPayloadGuardTest.AllowedException;
import com.mannschaft.app.common.architecture.DomainEventPayloadGuardTest.Violation;
import com.mannschaft.app.common.architecture.fixtures.eventpayload.api.PayloadFixtureEvents;
import com.mannschaft.app.common.ranchsource.api.SourceOutboxLeasedEvent;
import com.mannschaft.app.moduleevent.api.event.ModuleEventOperationalAlertEvent;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** {@link DomainEventPayloadGuardTest} の実コンパイル検体による契約テスト。 */
@DisplayName("Domain event payload 番人 自身の検体テスト")
@Tag(ArchUnitTestTag.ARCHUNIT)
class DomainEventPayloadGuardConditionTest {

    private static Set<String> keysOf(Class<?> type) {
        return DomainEventPayloadGuardTest.scanType(type).stream()
                .map(Violation::key)
                .collect(Collectors.toSet());
    }

    private static String key(Class<?> type, String suffix) {
        return type.getName() + suffix;
    }

    @Nested
    @DisplayName("候補型の認識")
    class 候補型の認識 {

        @Test
        @DisplayName("ReliableEvent の推移 interface と api の event／非Event名DomainEvent を候補として認識する")
        void ReliableEvent推移interfaceとapiDomainEventを候補として認識する() {
            assertThat(DomainEventPayloadGuardTest.isCandidate(PayloadFixtureEvents.TransitiveReliableEvent.class)).isTrue();
            assertThat(DomainEventPayloadGuardTest.isCandidate(PayloadFixtureEvents.ApiEvents.NestedApiEvent.class)).isTrue();
            assertThat(DomainEventPayloadGuardTest.isCandidate(PayloadFixtureEvents.ApiDomainInvoicePaid.class)).isTrue();
            assertThat(DomainEventPayloadGuardTest.isCandidate(PayloadFixtureEvents.AbstractApiPayloadBase.class)).isFalse();
        }

        @Test
        @DisplayName("実在 SourceOutboxLeasedEvent は内部 worker lease DTO として候補外にする")
        void 実在leaseDTOを候補外にする() {
            assertThat(DomainEventPayloadGuardTest.isCandidate(SourceOutboxLeasedEvent.class))
                    .as("有限 lease 応答の leaseToken を Registry payload 違反として誤検出しない")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("Long/UUID ID、scope、enum/time/boolean は許可する")
    void IDscopeとscalarを許可する() {
        assertThat(keysOf(PayloadFixtureEvents.ValidReliableEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("non-record API class は instance field の tenant scope を検査する")
    void 非recordAPIclassのscopeを検査する() {
        assertThat(keysOf(PayloadFixtureEvents.ApiScopedEventClass.class)).isEmpty();
    }

    @Nested
    @DisplayName("拒否する payload と型契約")
    class 拒否するpayloadと型契約 {

        @Test
        @DisplayName("String PII/secret と UUID token を直接の record component でも拒否する")
        void StringとUUIDtokenを拒否する() {
            assertThat(keysOf(PayloadFixtureEvents.StringAndTokenEvent.class))
                    .contains(key(PayloadFixtureEvents.StringAndTokenEvent.class, "#displayName -> FORBIDDEN_STRING_PAYLOAD"))
                    .contains(key(PayloadFixtureEvents.StringAndTokenEvent.class, "#resumeToken -> FORBIDDEN_UUID_TOKEN_PAYLOAD"));
        }

        @Test
        @DisplayName("継承 field・generic・配列・不明型を拒否する")
        void 安全なscalar以外を拒否する() {
            assertThat(keysOf(PayloadFixtureEvents.InheritedFieldEvent.class))
                    .contains(key(PayloadFixtureEvents.InheritedFieldEvent.class, " -> RELIABLE_EVENT_MUST_BE_RECORD"))
                    .contains(key(PayloadFixtureEvents.InheritedFieldEvent.class, "#displayName -> FORBIDDEN_STRING_PAYLOAD"));
            assertThat(keysOf(PayloadFixtureEvents.CollectionAndUnknownEvent.class))
                    .contains(key(PayloadFixtureEvents.CollectionAndUnknownEvent.class, "#ids -> FORBIDDEN_GENERIC_PAYLOAD"))
                    .contains(key(PayloadFixtureEvents.CollectionAndUnknownEvent.class, "#recipientIds -> FORBIDDEN_ARRAY_PAYLOAD"))
                    .contains(key(PayloadFixtureEvents.CollectionAndUnknownEvent.class, "#amount -> UNKNOWN_PAYLOAD_TYPE"));
        }

        @Test
        @DisplayName("ID/scope を表さない Long/UUID と secret 系の名前を拒否する")
        void identifier名を限定する() {
            assertThat(keysOf(PayloadFixtureEvents.MisnamedIdentifierEvent.class))
                    .contains(key(PayloadFixtureEvents.MisnamedIdentifierEvent.class,
                            "#amount -> FORBIDDEN_IDENTIFIER_NAME"))
                    .contains(key(PayloadFixtureEvents.MisnamedIdentifierEvent.class,
                            "#correlation -> FORBIDDEN_IDENTIFIER_NAME"));
        }

        @Test
        @DisplayName("tenant event は scope と record component の occurredAt を省略できない")
        void scopeとoccurredAtを必須にする() {
            assertThat(keysOf(PayloadFixtureEvents.MissingScopeAndOccurredAtEvent.class))
                    .contains(key(PayloadFixtureEvents.MissingScopeAndOccurredAtEvent.class, " -> MISSING_TENANT_SCOPE"))
                    .contains(key(PayloadFixtureEvents.MissingScopeAndOccurredAtEvent.class, " -> MISSING_OCCURRED_AT_COMPONENT"));
        }

        @Test
        @DisplayName("ReliableEvent の Instant は occurredAtInstant のみ許可する")
        void Instantを発生時刻に限定する() {
            assertThat(keysOf(PayloadFixtureEvents.InstantTimestampEvent.class)).isEmpty();
            assertThat(keysOf(PayloadFixtureEvents.UnrelatedInstantEvent.class))
                    .containsExactly(key(PayloadFixtureEvents.UnrelatedInstantEvent.class,
                            "#expiresAt -> UNKNOWN_PAYLOAD_TYPE"));
        }

        @Test
        @DisplayName("API tenant event も scope を省略できない")
        void APItenantEventのscopeを必須にする() {
            assertThat(keysOf(PayloadFixtureEvents.ApiTenantScopeMissingEvent.class))
                    .contains(key(PayloadFixtureEvents.ApiTenantScopeMissingEvent.class,
                            " -> MISSING_TENANT_SCOPE"))
                    .noneMatch(key -> key.contains("MISSING_OCCURRED_AT_COMPONENT"));
        }

        @Test
        @DisplayName("Event 接尾辞のない API DomainEvent も payload を検査する")
        void 非Event名のAPIDomainEventも検査する() {
            assertThat(keysOf(PayloadFixtureEvents.ApiDomainInvoicePaid.class))
                    .contains(key(PayloadFixtureEvents.ApiDomainInvoicePaid.class,
                            "#body -> FORBIDDEN_STRING_PAYLOAD"));
        }

        @Test
        @DisplayName("抽象基底の危険 payload は具象 API class の継承 field として検査する")
        void 継承fieldを検査する() {
            assertThat(keysOf(PayloadFixtureEvents.ApiInheritedPayloadEvent.class))
                    .contains(key(PayloadFixtureEvents.ApiInheritedPayloadEvent.class,
                            "#body -> FORBIDDEN_STRING_PAYLOAD"));
        }
    }

    @Nested
    @DisplayName("理由付き例外の台帳")
    class 理由付き例外の台帳 {

        @Test
        @DisplayName("実在 system ModuleEventOperationalAlertEvent は field と仮想 scope を限定して認める")
        void system既存イベントの限定例外を認める() {
            assertThat(keysOf(ModuleEventOperationalAlertEvent.class))
                    .as("ReliableEvent でない API 運用イベントに occurredAt/scope を強制しない")
                    .isEmpty();
            assertThat(DomainEventPayloadGuardTest.validateAllowedExceptions(List.of(new AllowedException(
                    ModuleEventOperationalAlertEvent.class.getName(), Set.of("kind"), "SYSTEM",
                    "system 運用異常。業務 ID/scope を持たず Registry 再投入対象でもない")),
                    Set.<Class<?>>of(ModuleEventOperationalAlertEvent.class))).isEmpty();
        }

        @Test
        @DisplayName("例外台帳の同名 field も通常の payload 型検査を免除しない")
        void 例外fieldも型検査する() {
            Class<?> type = PayloadFixtureEvents.ExceptionKindAsStringEvent.class;
            assertThat(DomainEventPayloadGuardTest.scanType(type, new AllowedException(
                    type.getName(), Set.of("kind"), "SYSTEM", "型検査を確認する専用検体")))
                    .extracting(Violation::key)
                    .contains(key(type, "#kind -> FORBIDDEN_STRING_PAYLOAD"));
        }

        @Test
        @DisplayName("空理由・重複・失効例外と field/scope の過剰許可を拒否する")
        void 不正な例外台帳を拒否する() {
            String alert = ModuleEventOperationalAlertEvent.class.getName();
            String stale = "com.example.api.event.RemovedEvent";
            String reliable = PayloadFixtureEvents.ValidReliableEvent.class.getName();
            List<String> violations = DomainEventPayloadGuardTest.validateAllowedExceptions(List.of(
                    new AllowedException(alert, Set.of("kind", "rawToken"), "", ""),
                    new AllowedException(alert, Set.of("kind"), "SYSTEM", "same FQCN twice"),
                    new AllowedException(reliable, Set.of("contractId", "operationId", "organizationId",
                            "scopeKind", "occurredAt", "replay"), "SYSTEM", "Reliable は仮想 scope 不可"),
                    new AllowedException(stale, Set.of(), "SYSTEM", "obsolete")),
                    Set.<Class<?>>of(ModuleEventOperationalAlertEvent.class, PayloadFixtureEvents.ValidReliableEvent.class));
            assertThat(violations)
                    .contains(alert + " -> EXCEPTION_REASON_REQUIRED")
                    .contains(alert + " -> DUPLICATE_EXCEPTION")
                    .contains(alert + "#rawToken -> EXCEPTION_FIELD_NOT_PRESENT")
                    .contains(alert + " -> EXCEPTION_VIRTUAL_SCOPE_REQUIRED")
                    .contains(reliable + " -> EXCEPTION_RELIABLE_EVENT_NOT_ALLOWED")
                    .contains(stale + " -> STALE_EXCEPTION");
        }
    }
}
