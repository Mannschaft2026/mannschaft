package com.mannschaft.app.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.common.event.DomainEvent;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.ranchsource.api.SourceOutboxLeasedEvent;
import com.mannschaft.app.moduleevent.api.event.ModuleEventOperationalAlertEvent;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Domain event payload 番人の実装先。
 *
 * <p>Registry へ残る ReliableEvent は再実行・運用者の目に触れるため、識別子・scope・発生時刻を運ぶ
 * record に限定する。API event は scope を必須とし、SYSTEM 運用異常だけは理由付き仮想 scope を持てる。</p>
 */
@SuppressWarnings("unused")
@Tag(ArchUnitTestTag.ARCHUNIT)
class DomainEventPayloadGuardTest {

    private static final String API_MARKER = ".api.";
    private static final Set<AllowedException> ALLOWED_EXCEPTIONS = Set.of(new AllowedException(
            ModuleEventOperationalAlertEvent.class.getName(), Set.of("kind"), "SYSTEM",
            "system 運用異常。業務 ID/scope を持たず Registry 再投入対象でもない"));

    record Violation(String key) { }

    record AllowedException(String fqcn, Set<String> allowedFields, String virtualScope, String reason) { }

    @Test
    @DisplayName("本番候補 payload は record・scope・安全な scalar だけで構成する")
    void 本番候補payloadを検査する() {
        Set<Class<?>> candidates = new LinkedHashSet<>();
        List<String> unresolved = new ArrayList<>();
        ProductionClasses.get().forEach(javaClass -> {
            boolean apiDomainEvent = isApiPackage(javaClass.getName()) && javaClass.isAssignableTo(DomainEvent.class);
            if (!isCandidateName(javaClass.getName()) && !javaClass.isAssignableTo(ReliableEvent.class)
                    && !apiDomainEvent) {
                return;
            }
            try {
                Class<?> type = Class.forName(javaClass.getName(), false,
                        DomainEventPayloadGuardTest.class.getClassLoader());
                if (isCandidate(type)) {
                    candidates.add(type);
                }
            } catch (ClassNotFoundException | LinkageError e) {
                unresolved.add(javaClass.getName() + " -> CANDIDATE_CLASS_UNRESOLVED");
            }
        });

        System.out.printf("[DomainEventPayloadGuard] candidate 件数: %d%n", candidates.size());
        assertThat(unresolved).as("candidate の Class<?> 解決失敗").isEmpty();
        assertThat(validateAllowedExceptions(new ArrayList<>(ALLOWED_EXCEPTIONS), candidates))
                .as("system 例外台帳").isEmpty();
        assertThat(candidates.stream().flatMap(type -> scanType(type, exceptionFor(type)).stream()).map(Violation::key)
                .collect(Collectors.toList())).as("payload 違反").isEmpty();
    }

    static List<Violation> scanType(Class<?> type) {
        return scanType(type, exceptionFor(type));
    }

    static List<Violation> scanType(Class<?> type, AllowedException exception) {
        if (!isCandidate(type)) {
            return List.of();
        }
        List<Violation> violations = new ArrayList<>();
        boolean reliable = ReliableEvent.class.isAssignableFrom(type);
        if (reliable && !type.isRecord()) {
            violations.add(new Violation(type.getName() + " -> RELIABLE_EVENT_MUST_BE_RECORD"));
        }

        RecordComponent[] components = type.isRecord() ? type.getRecordComponents() : new RecordComponent[0];
        boolean hasScope = false;
        boolean hasOccurredAt = false;
        for (RecordComponent component : components) {
            String name = component.getName();
            Class<?> componentType = component.getType();
            if (isScope(name)) {
                hasScope = componentType == Long.class || componentType == long.class;
                if (!hasScope) {
                    violations.add(new Violation(type.getName() + "#" + name + " -> INVALID_TENANT_SCOPE_TYPE"));
                }
            }
            boolean instantTimestamp = reliable && name.equals("occurredAtInstant");
            if (reliable && (instantTimestamp || name.equals("occurredAt"))) {
                Class<?> timestampType = instantTimestamp ? Instant.class : LocalDateTime.class;
                if (componentType == timestampType) {
                    hasOccurredAt = true;
                } else {
                    violations.add(new Violation(type.getName() + "#" + name + " -> INVALID_OCCURRED_AT_TYPE"));
                }
            }
            if (!instantTimestamp || componentType != Instant.class) {
                payloadViolation(type, name, componentType, component.getGenericType() != componentType, violations);
            }
            if (exception != null && !exception.allowedFields().contains(name)) {
                violations.add(new Violation(type.getName() + "#" + name + " -> EXCEPTION_FIELD_NOT_ALLOWED"));
            }
        }
        if (reliable && !hasOccurredAt) {
            violations.add(new Violation(type.getName() + " -> MISSING_OCCURRED_AT_COMPONENT"));
        }
        if (!type.isRecord()) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    String name = field.getName();
                    Class<?> fieldType = field.getType();
                    if (isScope(name)) {
                        hasScope = fieldType == Long.class || fieldType == long.class;
                        if (!hasScope) {
                            violations.add(new Violation(type.getName() + "#" + name
                                    + " -> INVALID_TENANT_SCOPE_TYPE"));
                        }
                    }
                    payloadViolation(type, name, fieldType, field.getGenericType() != fieldType, violations);
                    if (exception != null && !exception.allowedFields().contains(name)) {
                        violations.add(new Violation(type.getName() + "#" + name
                                + " -> EXCEPTION_FIELD_NOT_ALLOWED"));
                    }
                }
            }
        }
        if (exception == null && !hasScope) {
            violations.add(new Violation(type.getName() + " -> MISSING_TENANT_SCOPE"));
        }
        return violations;
    }

    static boolean isCandidate(Class<?> type) {
        if (type == SourceOutboxLeasedEvent.class && !ReliableEvent.class.isAssignableFrom(type)
                && !DomainEvent.class.isAssignableFrom(type)) {
            return false;
        }
        return !type.isInterface() && !Modifier.isAbstract(type.getModifiers())
                && (ReliableEvent.class.isAssignableFrom(type)
                        || (isApiPackage(type.getName()) && DomainEvent.class.isAssignableFrom(type))
                        || isCandidateName(type.getName())
                        || (type == SourceOutboxLeasedEvent.class && DomainEvent.class.isAssignableFrom(type)));
    }

    static List<String> validateAllowedExceptions(List<AllowedException> exceptions,
                                                   Set<Class<?>> discoveredCandidates) {
        List<String> violations = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AllowedException exception : exceptions) {
            String fqcn = exception.fqcn();
            if (!seen.add(fqcn)) {
                violations.add(fqcn + " -> DUPLICATE_EXCEPTION");
            }
            if (exception.reason() == null || exception.reason().isBlank()) {
                violations.add(fqcn + " -> EXCEPTION_REASON_REQUIRED");
            }
            if (exception.virtualScope() == null || exception.virtualScope().isBlank()) {
                violations.add(fqcn + " -> EXCEPTION_VIRTUAL_SCOPE_REQUIRED");
            } else if (!exception.virtualScope().equals("SYSTEM")) {
                violations.add(fqcn + " -> EXCEPTION_VIRTUAL_SCOPE_INVALID");
            }
            Class<?> candidate = discoveredCandidates.stream().filter(c -> c.getName().equals(fqcn)).findFirst().orElse(null);
            if (candidate == null) {
                violations.add(fqcn + " -> STALE_EXCEPTION");
                continue;
            }
            if (ReliableEvent.class.isAssignableFrom(candidate)) {
                violations.add(fqcn + " -> EXCEPTION_RELIABLE_EVENT_NOT_ALLOWED");
            }
            Set<String> fields = candidate.isRecord()
                    ? java.util.Arrays.stream(candidate.getRecordComponents()).map(RecordComponent::getName).collect(Collectors.toSet())
                    : Set.of();
            for (String field : exception.allowedFields()) {
                if (!fields.contains(field)) {
                    violations.add(fqcn + "#" + field + " -> EXCEPTION_FIELD_NOT_PRESENT");
                }
            }
            for (String field : fields) {
                if (!exception.allowedFields().contains(field)) {
                    violations.add(fqcn + "#" + field + " -> EXCEPTION_FIELD_NOT_ALLOWED");
                }
            }
        }
        return violations;
    }

    private static boolean isCandidateName(String name) {
        return isApiPackage(name) && name.endsWith("Event");
    }

    private static boolean isApiPackage(String name) {
        return name.contains(API_MARKER);
    }

    private static AllowedException exceptionFor(Class<?> type) {
        if (ReliableEvent.class.isAssignableFrom(type)) {
            return null;
        }
        return ALLOWED_EXCEPTIONS.stream()
                .filter(exception -> exception.fqcn().equals(type.getName()))
                .findFirst()
                .orElse(null);
    }

    private static boolean isScope(String name) {
        return name.equals("organizationId") || name.equals("teamId");
    }

    private static void payloadViolation(Class<?> owner, String name, Class<?> type, boolean generic,
                                         List<Violation> violations) {
        String key = owner.getName() + "#" + name;
        if (generic || Collection.class.isAssignableFrom(type)) {
            violations.add(new Violation(key + " -> FORBIDDEN_GENERIC_PAYLOAD"));
        } else if (type.isArray()) {
            violations.add(new Violation(key + " -> FORBIDDEN_ARRAY_PAYLOAD"));
        } else if (isSecretName(name) && type == UUID.class && name.toLowerCase(Locale.ROOT).contains("token")) {
            violations.add(new Violation(key + " -> FORBIDDEN_UUID_TOKEN_PAYLOAD"));
        } else if (isSecretName(name)) {
            violations.add(new Violation(key + " -> FORBIDDEN_SECRET_PAYLOAD"));
        } else if (type == String.class) {
            violations.add(new Violation(key + " -> FORBIDDEN_STRING_PAYLOAD"));
        } else if ((type == Long.class || type == long.class || type == UUID.class) && !isIdentifierName(name)) {
            violations.add(new Violation(key + " -> FORBIDDEN_IDENTIFIER_NAME"));
        } else if (!isAllowedScalar(type)) {
            violations.add(new Violation(key + " -> UNKNOWN_PAYLOAD_TYPE"));
        }
    }

    private static boolean isAllowedScalar(Class<?> type) {
        return type == Long.class || type == long.class || type == Boolean.class || type == boolean.class || type == UUID.class
                || type == LocalDateTime.class || type.isEnum();
    }

    private static boolean isIdentifierName(String name) {
        return name.equals("id") || name.endsWith("Id");
    }

    private static boolean isSecretName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("token") || lower.contains("secret") || lower.contains("password")
                || lower.contains("credential");
    }
}
