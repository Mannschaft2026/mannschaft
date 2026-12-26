package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261225-0240 試練: 予約管理の門 {@link ReservationManageAccessGate} の真理値表。
 *
 * <p>判定式（陣立て書・マスター裁定 2026-12-25）: {@code canManage(u, t)} ⇔
 * {@code AccessControlService#hasAdminOrPermissionInScope(u, t, "TEAM", MANAGE_RESERVATIONS)}（ADMIN、または
 * 当該チームの権限グループで MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN）<b>かつ</b>
 * {@code ScopeContentAccessGate#filterActiveMemberKindMembers(t, {u})} に本人が含まれる（在籍中・MEMBER 種別・
 * アーカイブなし・SUPPORTER 行なし・利用者が未削除かつ ACTIVE。Q3: 在籍を失ってロールだけ残った ADMIN は管理者として扱わない）。</p>
 *
 * <ul>
 *   <li>拒否は 403 {@code COMMON_002}（{@link ReservationManageAccessGate#requireManage}）。</li>
 *   <li>SpEL 用の {@code canManage(Authentication, teamId)} は未認証・数値でない名前を拒否し、利用者 ID 版と同じ判定をする。</li>
 *   <li>門は {@code @Transactional} を持たない（D-3T: tx の中で越境判定をしない）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261225-0240 ReservationManageAccessGate の真理値表")
class ReservationManageAccessGateTest {

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 10L;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private ReservationManageAccessGate gate;

    private void stub(boolean adminOrPermission, boolean activeMember) {
        lenient().when(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM",
                "MANAGE_RESERVATIONS")).thenReturn(adminOrPermission);
        lenient().when(scopeContentAccessGate.filterActiveMemberKindMembers(TEAM_ID, List.of(USER_ID)))
                .thenReturn(activeMember ? Set.of(USER_ID) : Set.of());
    }

    @ParameterizedTest(name = "ADMIN か権限ありDEPUTY={0} × 在籍中のMEMBER種別={1} → {2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    @DisplayName("canManage(userId, teamId) は 2 条件の AND")
    void canManage_truthTable(boolean adminOrPermission, boolean activeMember, boolean expected) {
        stub(adminOrPermission, activeMember);

        assertThat(gate.canManage(USER_ID, TEAM_ID)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "ADMIN か権限ありDEPUTY={0} × 在籍中のMEMBER種別={1} → {2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    @DisplayName("canManage(Authentication, teamId) は利用者 ID 版と同じ判定")
    void canManageByAuthentication_truthTable(boolean adminOrPermission, boolean activeMember, boolean expected) {
        stub(adminOrPermission, activeMember);
        Authentication auth = new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of());

        assertThat(gate.canManage(auth, TEAM_ID)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "ADMIN か権限ありDEPUTY={0} × 在籍中のMEMBER種別={1} → 許可={2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    @DisplayName("requireManage は許可なら何もせず、拒否なら 403 COMMON_002")
    void requireManage_truthTable(boolean adminOrPermission, boolean activeMember, boolean allowed) {
        stub(adminOrPermission, activeMember);

        if (allowed) {
            assertThatCode(() -> gate.requireManage(USER_ID, TEAM_ID)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> gate.requireManage(USER_ID, TEAM_ID))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        }
    }

    @Test
    @DisplayName("権限の判定が偽なら在籍の照会をしない（短絡）")
    void shortCircuitsMembershipQuery() {
        given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_RESERVATIONS"))
                .willReturn(false);

        assertThat(gate.canManage(USER_ID, TEAM_ID)).isFalse();
        verify(scopeContentAccessGate, never()).filterActiveMemberKindMembers(any(), anyCollection());
    }

    @Test
    @DisplayName("未ログイン（利用者 ID が null）・チーム ID が null は照会せず拒否")
    void nullInputsAreDenied() {
        assertThat(gate.canManage((Long) null, TEAM_ID)).isFalse();
        assertThat(gate.canManage(USER_ID, null)).isFalse();
        assertThatThrownBy(() -> gate.requireManage(null, TEAM_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        verifyNoInteractions(accessControlService, scopeContentAccessGate);
    }

    @Test
    @DisplayName("Authentication が null・未認証・数値でない名前は照会せず拒否")
    void invalidAuthenticationIsDenied() {
        TestingAuthenticationToken unauthenticated = new TestingAuthenticationToken(USER_ID.toString(), null);
        unauthenticated.setAuthenticated(false);

        assertThat(gate.canManage((Authentication) null, TEAM_ID)).isFalse();
        assertThat(gate.canManage(unauthenticated, TEAM_ID)).isFalse();
        assertThat(gate.canManage(new UsernamePasswordAuthenticationToken("anonymousUser", null, List.of()),
                TEAM_ID)).isFalse();
        verifyNoInteractions(accessControlService, scopeContentAccessGate);
    }

    @Test
    @DisplayName("権限名は MANAGE_RESERVATIONS で、TEAM スコープだけを照会する")
    void permissionAndScopeAreFixed() {
        stub(true, true);

        gate.canManage(USER_ID, TEAM_ID);

        assertThat(ReservationManageAccessGate.MANAGE_RESERVATIONS).isEqualTo("MANAGE_RESERVATIONS");
        verify(accessControlService).hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_RESERVATIONS");
        verify(accessControlService, never()).isAdminOrAbove(anyLong(), anyLong(), anyString());
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @ParameterizedTest(name = "ADMIN か DEPUTY_ADMIN={0} × 在籍中のMEMBER種別={1} → {2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    @DisplayName("canEditResourceName（呼び方の腕・Q1）は ADMIN / DEPUTY_ADMIN と在籍の AND（MANAGE_RESERVATIONS は問わない。検分指摘 2）")
    void canEditResourceName_truthTable(boolean adminOrDeputy, boolean activeMember, boolean expected) {
        lenient().when(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).thenReturn(adminOrDeputy);
        lenient().when(scopeContentAccessGate.filterActiveMemberKindMembers(TEAM_ID, List.of(USER_ID)))
                .thenReturn(activeMember ? Set.of(USER_ID) : Set.of());
        Authentication auth = new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of());

        assertThat(gate.canEditResourceName(auth, TEAM_ID)).isEqualTo(expected);
        verify(accessControlService, never()).hasAdminOrPermissionInScope(any(), any(), any(), any());
    }

    @Test
    @DisplayName("canEditResourceName は未認証・数値でない名前・チーム ID が null を照会せず拒否")
    void canEditResourceName_invalidInputsAreDenied() {
        assertThat(gate.canEditResourceName(null, TEAM_ID)).isFalse();
        assertThat(gate.canEditResourceName(
                new UsernamePasswordAuthenticationToken("anonymous", null, List.of()), TEAM_ID)).isFalse();
        assertThat(gate.canEditResourceName(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()), null)).isFalse();
        verifyNoInteractions(accessControlService, scopeContentAccessGate);
    }

    @Test
    @DisplayName("SpEL の Bean 名は reservationManageAccessGate で、クラスにもメソッドにも @Transactional を付けない")
    void beanNameAndNoTransaction() {
        Component component = ReservationManageAccessGate.class.getAnnotation(Component.class);
        assertThat(component).isNotNull();
        assertThat(component.value()).isEqualTo("reservationManageAccessGate");
        assertThat(ReservationManageAccessGate.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(ReservationManageAccessGate.class.isAnnotationPresent(
                jakarta.transaction.Transactional.class)).isFalse();
        for (Method m : ReservationManageAccessGate.class.getDeclaredMethods()) {
            assertThat(m.isAnnotationPresent(Transactional.class)).as(m.getName()).isFalse();
        }
        assertThat(Arrays.stream(ReservationManageAccessGate.class.getMethods())
                .filter(m -> m.getName().equals("canManage")).count()).isEqualTo(2);
    }
}
