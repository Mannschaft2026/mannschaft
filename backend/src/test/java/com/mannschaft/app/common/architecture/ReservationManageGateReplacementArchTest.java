package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.security.AccessGuard;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-0240 試練（AC-12）: 予約管理の判定を「ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN だけ」へ
 * 置き換えた後の<b>置換漏れ防止</b>（型は {@code ShiftManageGateReplacementArchTest}）。
 *
 * <p>{@code com.mannschaft.app.reservation..} のクラスは、DEPUTY_ADMIN を一律に管理者とみなす次の呼び出しをしてはならない。
 * 管理者の判定は {@code ReservationManageAccessGate}（{@code hasAdminOrPermissionInScope} と在籍の門だけを使う）を通す。</p>
 * <ul>
 *   <li>{@code AccessControlService#isAdminOrAbove} / {@code #checkAdminOrAbove} / {@code #isAdmin}</li>
 *   <li>{@code ScopeContentAccessGate#isScopeAdminOrAbove} / {@code #isScopeAdmin}</li>
 *   <li>{@code AccessGuard#isScopeAdmin}（Java からの呼び出し。SpEL は {@code ReservationManagePermissionDeclarationTest} が見る）</li>
 * </ul>
 *
 * <p>呼び方の腕（{@code PATCH /reservation-settings}。Q1）だけは、権限を問わず在籍中の ADMIN / DEPUTY_ADMIN を通す仕様なので、
 * 門の {@code canEditResourceName} から {@code AccessControlService#isAdminOrAbove} を呼ぶ 1 組だけを {@link #ALLOWED_CALLS} に
 * 呼び出しの組で載せる（クラスごとの免除にはしない。検分指摘 2 で SpEL の {@code @accessGuard.isScopeAdmin} から門へ移し、
 * 在籍の判定を足した）。この 1 組が実在することも検査し、取り残しを防ぐ。クラス単位の許可表は空。凍結ストアは使わない
 * （違反は 0 件が正）。検出力は合成クラスの陽性・陰性対照で示す。</p>
 */
@DisplayName("CMP-261225-0240 予約の MANAGE_RESERVATIONS 置換漏れ防止")
@Tag(ArchUnitTestTag.ARCHUNIT)
class ReservationManageGateReplacementArchTest {

    private static final String RESERVATION_PACKAGE_PREFIX = "com.mannschaft.app.reservation.";
    private static final String RESERVATION_GATE = "com.mannschaft.app.reservation.service.ReservationManageAccessGate";
    private static final String ACCESS_CONTROL = AccessControlService.class.getName();
    private static final String CONTENT_GATE = ScopeContentAccessGate.class.getName();
    private static final String ACCESS_GUARD = AccessGuard.class.getName();

    /** 禁止する呼び出し: 「所有者 FQN#メソッド名」。 */
    private static final Set<String> FORBIDDEN = Set.of(
            ACCESS_CONTROL + "#isAdminOrAbove",
            ACCESS_CONTROL + "#checkAdminOrAbove",
            ACCESS_CONTROL + "#isAdmin",
            CONTENT_GATE + "#isScopeAdminOrAbove",
            CONTENT_GATE + "#isScopeAdmin",
            ACCESS_GUARD + "#isScopeAdmin");

    /** 禁止呼び出しの許可表（呼び出し元クラス FQN → 理由）。現在は空。残す呼び出しは理由を必ず書く。 */
    static final java.util.Map<String, String> ALLOWED_CALLERS = java.util.Map.of();

    /**
     * 禁止呼び出しのうち、呼び出しの組（「呼び出し元 FQN#メソッド -> 所有者 FQN#メソッド」）で許すもの → 理由。
     * 呼び方の腕（Q1）は MANAGE_RESERVATIONS を問わず DEPUTY_ADMIN を通す仕様（在籍は同じ門で別に要求する）。
     */
    static final java.util.Map<String, String> ALLOWED_CALLS = java.util.Map.of(
            RESERVATION_GATE + "#canEditResourceName -> " + ACCESS_CONTROL + "#isAdminOrAbove",
            "PATCH /reservation-settings の呼び方の腕（Q1: 権限のない DEPUTY_ADMIN も呼び方だけは変えられる。在籍は filterActiveMemberKindMembers で要求）");

    @Test
    @DisplayName("reservation パッケージは DEPUTY_ADMIN を一律に通す判定を呼ばない（許可表を除く）")
    void reservationDoesNotCallBlanketAdminGates() {
        assertThat(violations(ProductionClasses.get(), RESERVATION_PACKAGE_PREFIX, ALLOWED_CALLERS.keySet()).stream()
                .filter(v -> !ALLOWED_CALLS.containsKey(v))).isEmpty();
    }

    @Test
    @DisplayName("呼び出しの組の許可表は実在する呼び出しだけを載せる（取り残しなし）")
    void allowedCallsAreStillPresent() {
        assertThat(violations(ProductionClasses.get(), RESERVATION_PACKAGE_PREFIX, Set.of()))
                .containsAll(ALLOWED_CALLS.keySet());
    }

    @Test
    @DisplayName("門 ReservationManageAccessGate が実在し、禁止の呼び出しを自分でもしない")
    void gateExistsAndIsClean() {
        assertThat(ProductionClasses.get().contain(RESERVATION_GATE)).isTrue();
        assertThat(violations(ProductionClasses.get(), RESERVATION_PACKAGE_PREFIX, Set.of()).stream()
                .filter(v -> v.startsWith(RESERVATION_GATE + "#"))
                .filter(v -> !ALLOWED_CALLS.containsKey(v))).isEmpty();
    }

    /** 1-B の置き換え先: 呼び出し元クラス FQN → そこから呼ぶべき「所有者 FQN#メソッド名」。 */
    static final java.util.Map<String, String> REQUIRED_GATE_CALLS = java.util.Map.of(
            "com.mannschaft.app.reservation.service.ReservationDetailFacade", RESERVATION_GATE + "#canManage",
            "com.mannschaft.app.reservation.controller.ReservationGroupController", RESERVATION_GATE + "#canManage",
            "com.mannschaft.app.reservation.controller.ReservationMenuController", RESERVATION_GATE + "#canManage",
            "com.mannschaft.app.reservation.ws.EmergencyClosureStompAccess", RESERVATION_GATE + "#canManage",
            "com.mannschaft.app.reservation.controller.ReservationBusinessHourController",
            RESERVATION_GATE + "#requireManage",
            "com.mannschaft.app.dashboard.service.AdminLensSummaryFacade", RESERVATION_GATE + "#canManage",
            "com.mannschaft.app.reservation.event.ReservationAdminNotificationEventListener",
            CONTENT_GATE + "#listActiveTeamAdminRecipients");

    @Test
    @DisplayName("1-B: 管理者の腕・通知の宛先・管理者レンズは門（または宛先の正本）を通す")
    void replacedCallSitesUseTheGate() {
        JavaClasses production = ProductionClasses.get();
        java.util.Map<String, Boolean> calls = new java.util.TreeMap<>();
        REQUIRED_GATE_CALLS.forEach((caller, target) -> calls.put(caller + " -> " + target,
                production.get(caller).getMethodCallsFromSelf().stream()
                        .anyMatch(c -> (c.getTargetOwner().getName() + "#" + c.getTarget().getName()).equals(target))));
        assertThat(calls).as("門を呼んでいない置き換え先").doesNotContainValue(false);
    }

    @Test
    @DisplayName("予約通知の宛先は role の Repository を直接引かない（宛先の正本 listActiveTeamAdminRecipients に寄せる）")
    void notificationListenerDoesNotReadRoleRepository() {
        String listener = "com.mannschaft.app.reservation.event.ReservationAdminNotificationEventListener";
        assertThat(ProductionClasses.get().get(listener).getDirectDependenciesFromSelf().stream()
                .map(d -> d.getTargetClass().getName())
                .filter(n -> n.startsWith("com.mannschaft.app.role.")))
                .as("role ドメインへの直接依存").isEmpty();
    }

    @Test
    @DisplayName("許可表の各エントリは理由が書かれ、実在するクラスを指す")
    void allowedCallersHaveReasonAndExist() {
        ALLOWED_CALLERS.forEach((caller, reason) -> {
            assertThat(reason).as("理由: " + caller).isNotBlank();
            assertThat(ProductionClasses.get().contain(caller)).as("実在: " + caller).isTrue();
        });
    }

    @Test
    @DisplayName("陽性対照: 6 つの禁止呼び出しを持つ合成クラスはちょうど 6 件検出される")
    void positiveControlDetectsAllForbiddenCalls() {
        JavaClasses fixture = new ClassFileImporter().importClasses(ViolatingFixture.class);
        List<String> found = violations(fixture, ViolatingFixture.class.getPackageName(), Set.of());
        assertThat(found).hasSize(FORBIDDEN.size()).hasSize(6);
        for (String forbidden : FORBIDDEN) {
            assertThat(found).as(forbidden).anyMatch(v -> v.endsWith(" -> " + forbidden));
        }
    }

    @Test
    @DisplayName("陰性対照: 許可された呼び出し・例外クラス・対象外パッケージでは検出しない")
    void negativeControlsAreNotFlagged() {
        JavaClasses violating = new ClassFileImporter().importClasses(ViolatingFixture.class);
        assertThat(violations(violating, ViolatingFixture.class.getPackageName(),
                Set.of(ViolatingFixture.class.getName()))).isEmpty();
        assertThat(violations(violating, "com.mannschaft.app.reservationx.", Set.of())).isEmpty();
        JavaClasses clean = new ClassFileImporter().importClasses(CleanFixture.class);
        assertThat(violations(clean, CleanFixture.class.getPackageName(), Set.of())).isEmpty();
    }

    static List<String> violations(JavaClasses classes, String packagePrefix, Set<String> exemptClasses) {
        String prefix = packagePrefix.endsWith(".") ? packagePrefix : packagePrefix + ".";
        return classes.stream()
                .filter(c -> (c.getPackageName() + ".").startsWith(prefix))
                .filter(c -> !exemptClasses.contains(c.getName()))
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(ReservationManageGateReplacementArchTest::isForbidden)
                .map(call -> call.getOriginOwner().getName() + "#" + call.getOrigin().getName()
                        + " -> " + call.getTargetOwner().getName() + "#" + call.getTarget().getName())
                .sorted()
                .collect(Collectors.toList());
    }

    private static boolean isForbidden(JavaMethodCall call) {
        return FORBIDDEN.contains(call.getTargetOwner().getName() + "#" + call.getTarget().getName());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 合成クラス（実行はされない。呼び出し先の参照だけが検査対象）
    // ═════════════════════════════════════════════════════════════════════

    @SuppressWarnings("unused")
    static class ViolatingFixture {
        void all(AccessControlService access, ScopeContentAccessGate gate, AccessGuard guard) {
            access.isAdminOrAbove(1L, 2L, "TEAM");
            access.checkAdminOrAbove(1L, 2L, "TEAM");
            access.isAdmin(1L, 2L, "TEAM");
            gate.isScopeAdminOrAbove(1L, 2L, "TEAM");
            gate.isScopeAdmin(1L, 2L, "TEAM");
            guard.isScopeAdmin(null, 2L, "TEAM");
        }
    }

    @SuppressWarnings("unused")
    static class CleanFixture {
        boolean allowed(AccessControlService access, ScopeContentAccessGate gate) {
            return access.hasAdminOrPermissionInScope(1L, 2L, "TEAM", "MANAGE_RESERVATIONS")
                    && !gate.filterActiveMemberKindMembers(2L, List.of(1L)).isEmpty()
                    && gate.canAccessScopeContent(1L, 2L, "TEAM");
        }
    }
}
