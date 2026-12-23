package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.ReservationDayOfWeek;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261216-1048 PR-3: 生成の担当者の判定と警告の起動（{@link ReservationGenerationStaffGuard}）。
 *
 * <ul>
 *   <li>担当者の判定は {@link ScopeContentAccessGate#filterActiveTeamStaff} の 1 本だけ（自前で判定しない）。担当者 0 人なら照会しない。</li>
 *   <li>判定の照会が例外なら、そのまま投げる（担当なしで全部作ることはしない）。</li>
 *   <li>宛先は {@link ScopeContentAccessGate#listActiveTeamAdminRecipients}（MANAGE_RESERVATIONS）で解決する
 *       （在籍の絞り込みは門の中。role の Service を直接呼ばない）。警告の失敗は生成を止めない。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261216-1048 PR-3 ReservationGenerationStaffGuard")
class ReservationGenerationStaffGuardTest {

    private static final Long TEAM_ID = 10L;
    private static final Long BAD = 55L;
    private static final Long GOOD = 77L;
    private static final Long ADMIN = 1L;

    @Mock private ScopeContentAccessGate gate;
    @Mock private ReservationTemplateStaffWarningService warningService;
    @InjectMocks private ReservationGenerationStaffGuard guard;

    @Test
    @DisplayName("担当者が全員 null なら照会せず、全テンプレを担当なしにする")
    void allNull_noQuery() {
        ReservationSlotTemplateEntity a = template(null, null);
        ReservationSlotTemplateEntity b = template(null, null);

        Map<UUID, Long> result = guard.resolveStaffForGeneration(TEAM_ID, List.of(a, b));

        assertThat(result).containsEntry(a.getId(), null).containsEntry(b.getId(), null);
        verifyNoInteractions(gate, warningService);
    }

    @Test
    @DisplayName("なれない人は null、なれる人はその人。判定は filterActiveTeamStaff の 1 回だけ")
    void mixed_judgedOnce() {
        ReservationSlotTemplateEntity bad = template(BAD, null);
        ReservationSlotTemplateEntity bad2 = template(BAD, null);
        ReservationSlotTemplateEntity good = template(GOOD, null);
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willReturn(Set.of(GOOD));
        given(gate.listActiveTeamAdminRecipients(TEAM_ID, "MANAGE_RESERVATIONS")).willReturn(List.of(ADMIN));

        Map<UUID, Long> result = guard.resolveStaffForGeneration(TEAM_ID, List.of(bad, bad2, good));

        assertThat(result).containsEntry(bad.getId(), null).containsEntry(bad2.getId(), null)
                .containsEntry(good.getId(), GOOD);
        ArgumentCaptor<Collection<Long>> ids = captor();
        verify(gate).filterActiveTeamStaff(eq(TEAM_ID), ids.capture());
        assertThat(ids.getValue()).containsExactlyInAnyOrder(BAD, GOOD);
        ArgumentCaptor<Map<UUID, Long>> unassignable = captor();
        ArgumentCaptor<Map<UUID, Long>> assignable = captor();
        ArgumentCaptor<List<Long>> recipients = captor();
        verify(warningService).claimAndPublish(eq(TEAM_ID), unassignable.capture(), assignable.capture(),
                recipients.capture());
        assertThat(unassignable.getValue()).containsOnlyKeys(bad.getId(), bad2.getId()).containsValue(BAD);
        assertThat(assignable.getValue()).as("列が NULL のなれるテンプレは解除の対象にしない").isEmpty();
        assertThat(recipients.getValue()).as("在籍に絞った宛先").containsExactly(ADMIN);
    }

    @Test
    @DisplayName("なれる人のテンプレで通知済みの列が立っているものだけを解除の対象に渡し、そのときは宛先を解決しない")
    void assignableWithFlag_resetOnly() {
        ReservationSlotTemplateEntity good = template(GOOD, LocalDateTime.of(2026, 12, 1, 0, 0));
        ReservationSlotTemplateEntity goodClean = template(GOOD, null);
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willReturn(Set.of(GOOD));

        guard.resolveStaffForGeneration(TEAM_ID, List.of(good, goodClean));

        verify(warningService).claimAndPublish(TEAM_ID, Map.of(), Map.of(good.getId(), GOOD), List.of());
        verify(gate, never()).listActiveTeamAdminRecipients(any(), anyString());
    }

    @Test
    @DisplayName("全員なれる人で列も立っていなければ、警告の処理を呼ばない")
    void allAssignableClean_noWarning() {
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willReturn(Set.of(GOOD));
        guard.resolveStaffForGeneration(TEAM_ID, List.of(template(GOOD, null)));
        verifyNoInteractions(warningService);
        verify(gate, never()).listActiveTeamAdminRecipients(any(), anyString());
    }

    @Test
    @DisplayName("AC3-13 担当資格の照会が例外なら投げる（警告も呼ばない）")
    void judgementFailure_propagates() {
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willThrow(new IllegalStateException("DB"));
        assertThatThrownBy(() -> guard.resolveStaffForGeneration(TEAM_ID, List.of(template(BAD, null))))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(warningService);
    }

    @Test
    @DisplayName("AC3-7/3-13 警告（確保・発行）の例外は生成を止めない")
    void warningFailure_isolated() {
        ReservationSlotTemplateEntity bad = template(BAD, null);
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willReturn(Set.of());
        given(gate.listActiveTeamAdminRecipients(TEAM_ID, "MANAGE_RESERVATIONS")).willReturn(List.of(ADMIN));
        given(warningService.claimAndPublish(any(), anyMap(), anyMap(), anyList()))
                .willThrow(new IllegalStateException("確保の失敗"));

        Map<UUID, Long> result = guard.resolveStaffForGeneration(TEAM_ID, List.of(bad));

        assertThat(result).containsEntry(bad.getId(), null);
    }

    @Test
    @DisplayName("宛先の解決の例外も生成を止めない（確保もしない）")
    void recipientFailure_isolated() {
        ReservationSlotTemplateEntity bad = template(BAD, null);
        given(gate.filterActiveTeamStaff(eq(TEAM_ID), anyCollection())).willReturn(Set.of());
        given(gate.listActiveTeamAdminRecipients(eq(TEAM_ID), anyString()))
                .willThrow(new IllegalStateException("宛先の失敗"));

        Map<UUID, Long> result = guard.resolveStaffForGeneration(TEAM_ID, List.of(bad));

        assertThat(result).containsEntry(bad.getId(), null);
        verify(warningService, never()).claimAndPublish(any(), anyMap(), anyMap(), anyList());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> ArgumentCaptor<T> captor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Object.class);
    }

    private static ReservationSlotTemplateEntity template(Long staff, LocalDateTime notifiedAt) {
        ReservationSlotTemplateEntity entity = ReservationSlotTemplateEntity.builder()
                .teamId(TEAM_ID)
                .dayOfWeek(ReservationDayOfWeek.MON)
                .startTime(LocalTime.of(10, 0))
                .endTime(LocalTime.of(11, 0))
                .staffUserId(staff)
                .staffWarningNotifiedAt(notifiedAt)
                .build();
        entity.setId(UUID.randomUUID());
        return entity;
    }
}
