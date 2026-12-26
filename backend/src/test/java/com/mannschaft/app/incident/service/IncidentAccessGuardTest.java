package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class IncidentAccessGuardTest {
    /** SYSTEM_ADMIN は運用管理専用。在籍が無ければ部外者と同一の 404（docs/security/03 §3.6）。 */
    @Test
    void systemAdminWithoutMembershipIsConcealed() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAccessGuard guard = guard(access, mock(IncidentAssignmentRepository.class), Set.of());
        given(access.isSystemAdmin(1L)).willReturn(true);
        assertRejected(() -> guard.requireVisibleOrConceal(incident(), 1L), IncidentErrorCode.INCIDENT_002);
    }

    @Test
    void unrelatedMemberIsConcealed() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAccessGuard guard = guard(access, mock(IncidentAssignmentRepository.class), Set.of());
        given(access.isMember(2L, 10L, "TEAM")).willReturn(true);
        assertThatThrownBy(() -> guard.requireVisibleOrConceal(incident(), 2L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(IncidentErrorCode.INCIDENT_002);
    }

    @Test
    void reporterAndUserAssigneeCanViewButSupporterReporterIsConcealed() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAssignmentRepository assignments = mock(IncidentAssignmentRepository.class);
        IncidentAccessGuard guard = guard(access, assignments, Set.of());
        given(access.isMember(3L, 10L, "TEAM")).willReturn(true);
        assertThat(guard.requireVisibleOrConceal(incident(), 3L)).isFalse();
        given(access.isMember(4L, 10L, "TEAM")).willReturn(true);
        given(assignments.existsByIncidentIdAndUserIdAndAssigneeType(100L, 4L, "USER")).willReturn(true);
        assertThat(guard.requireVisibleOrConceal(incident(), 4L)).isFalse();
        given(access.isSupporter(3L, 10L, "TEAM")).willReturn(true);
        assertThatThrownBy(() -> guard.requireVisibleOrConceal(incident(), 3L)).isInstanceOf(BusinessException.class);
    }

    @Test
    void listAllowsScopeAdminButRejectsSystemAdminAndSupporter() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAccessGuard guard = guard(access, mock(IncidentAssignmentRepository.class), Set.of());
        given(access.isSystemAdmin(1L)).willReturn(true);
        assertRejected(() -> guard.requireListVisibility(1L, 10L, "TEAM"), CommonErrorCode.COMMON_002);
        given(access.isMember(2L, 10L, "TEAM")).willReturn(true);
        given(access.isAdminOrAbove(2L, 10L, "TEAM")).willReturn(true);
        assertThat(guard.requireListVisibility(2L, 10L, "TEAM")).isTrue();
        given(access.isMember(3L, 10L, "TEAM")).willReturn(true);
        given(access.isSupporter(3L, 10L, "TEAM")).willReturn(true);
        assertThatThrownBy(() -> guard.requireListVisibility(3L, 10L, "TEAM")).isInstanceOf(BusinessException.class);
    }

    /** 非公開チーム（MEMBERS_AND_ABOVE）では、上限を越える在籍者・在籍なしでロールだけ残る ADMIN は部外者と同じ拒否になる。 */
    @Test
    void 非公開チームの上限を越える閲覧者は部外者と同一の拒否になる() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAccessGuard guard = guard(access, mock(IncidentAssignmentRepository.class), Set.of(10L));
        // 上限を越える在籍者（正式メンバーでない在籍）。報告者本人でも見せない
        given(access.isMember(3L, 10L, "TEAM")).willReturn(true);
        given(access.isRegularMemberOrAbove(3L, 10L, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> guard.requireVisibleOrConceal(incident(), 3L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(IncidentErrorCode.INCIDENT_002);
        assertThatThrownBy(() -> guard.requireListVisibility(3L, 10L, "TEAM"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        // 在籍を失い user_roles に ADMIN だけ残った人（在籍なし）
        given(access.isAdminOrAbove(5L, 10L, "TEAM")).willReturn(true);
        assertThatThrownBy(() -> guard.requireVisibleOrConceal(incident(), 5L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(IncidentErrorCode.INCIDENT_002);
        assertThatThrownBy(() -> guard.requireListVisibility(5L, 10L, "TEAM"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
        // 正式メンバーの ADMIN は従来どおり
        given(access.isMember(6L, 10L, "TEAM")).willReturn(true);
        given(access.isRegularMemberOrAbove(6L, 10L, "TEAM")).willReturn(true);
        given(access.isAdminOrAbove(6L, 10L, "TEAM")).willReturn(true);
        assertThat(guard.requireVisibleOrConceal(incident(), 6L)).isTrue();
        assertThat(guard.requireListVisibility(6L, 10L, "TEAM")).isTrue();
    }

    /** SYSTEM_ADMIN にも親チーム上限の免除は無い。在籍なしも、上限を越える在籍（正式メンバーでない）も部外者と同じ拒否。 */
    @Test
    void SYSTEM_ADMINは非公開チームでも部外者と同一の拒否になる() {
        AccessControlService access = mock(AccessControlService.class);
        IncidentAccessGuard guard = guard(access, mock(IncidentAssignmentRepository.class), Set.of(10L));
        given(access.isSystemAdmin(1L)).willReturn(true);
        assertRejected(() -> guard.requireVisibleOrConceal(incident(), 1L), IncidentErrorCode.INCIDENT_002);
        assertRejected(() -> guard.requireListVisibility(1L, 10L, "TEAM"), CommonErrorCode.COMMON_002);
        // 報告者本人（3L）でも、上限を越える在籍なら SYSTEM_ADMIN を理由に見せない
        given(access.isSystemAdmin(3L)).willReturn(true);
        given(access.isMember(3L, 10L, "TEAM")).willReturn(true);
        given(access.isRegularMemberOrAbove(3L, 10L, "TEAM")).willReturn(false);
        assertRejected(() -> guard.requireVisibleOrConceal(incident(), 3L), IncidentErrorCode.INCIDENT_002);
        assertRejected(() -> guard.requireListVisibility(3L, 10L, "TEAM"), CommonErrorCode.COMMON_002);
    }

    private static void assertRejected(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(expected);
    }

    private static IncidentAccessGuard guard(AccessControlService access, IncidentAssignmentRepository assignments,
                                             Set<Long> membersOnlyTeamIds) {
        MembersOnlyTeamQuery query = mock(MembersOnlyTeamQuery.class);
        given(query.findMembersOnlyTeamIds(org.mockito.ArgumentMatchers.anyCollection())).willAnswer(inv -> {
            java.util.Collection<Long> ids = inv.getArgument(0);
            return ids.stream().filter(membersOnlyTeamIds::contains).collect(java.util.stream.Collectors.toSet());
        });
        return new IncidentAccessGuard(access, assignments, new ScopeContentAccessGate(access, query));
    }

    private IncidentEntity incident() {
        return IncidentEntity.builder().id(100L).scopeType("TEAM").scopeId(10L).reportedBy(3L).build();
    }
}
