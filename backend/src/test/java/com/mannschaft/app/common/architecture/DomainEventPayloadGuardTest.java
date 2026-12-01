package com.mannschaft.app.common.architecture;

import java.util.List;
import java.util.Set;

/**
 * Domain event payload 番人の実装先。
 *
 * <p>CMP-261201-0919 の試練をコンパイル可能に保つための最小骨格である。判定実装は RED を
 * green 化する担当で追加する。ここで空集合を返すのは許可ではなく、条件テストの負例を確実に
 * 赤くするためである。</p>
 */
@SuppressWarnings("unused")
class DomainEventPayloadGuardTest {

    record Violation(String key) { }

    record AllowedException(String fqcn, Set<String> allowedFields, String virtualScope, String reason) { }

    static List<Violation> scanType(Class<?> type) {
        return List.of();
    }

    static boolean isCandidate(Class<?> type) {
        return false;
    }

    static List<String> validateAllowedExceptions(List<AllowedException> exceptions,
                                                   Set<Class<?>> discoveredCandidates) {
        return List.of();
    }
}
