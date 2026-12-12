package com.mannschaft.app.membership.service;

import com.mannschaft.app.membership.domain.EffortShareDisposition;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import com.mannschaft.app.membership.repository.MembershipRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-T: 非公開化の一括退出が人数に比例したイベントを出さないこと（{@link MembershipsBulkEndedEvent} は 1 件）の番人。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 MembersOnlyTransitionMembershipService 単体テスト")
class MembersOnlyTransitionMembershipServiceTest {

    private static final Long TEAM_ID = 10L;

    @Mock private MembershipRepository membershipRepository;
    @Mock private MemberPositionRepository memberPositionRepository;
    @Mock private ApplicationEventPublisher eventPublisher;

    private MembersOnlyTransitionMembershipService service;

    @BeforeEach
    void setUp() {
        service = new MembersOnlyTransitionMembershipService(membershipRepository, memberPositionRepository,
                eventPublisher, Clock.fixed(Instant.parse("2026-12-09T03:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("AC-0159-53: サポーター 3 人を外しても MembershipsBulkEndedEvent は 1 件だけ（3 件にならない）")
    void 一括退出のイベントは1件() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.of(new Object[]{101L, 21L}, new Object[]{102L, 22L}, new Object[]{103L, 23L}));
        given(membershipRepository.endActiveByScopeAndRoleKind(eq(ScopeType.TEAM), eq(TEAM_ID), eq(RoleKind.SUPPORTER),
                eq(LeaveReason.REMOVED), eq(EffortShareDisposition.REVOKED), any())).willReturn(3);

        List<Long> removed = service.endForMembersOnlyTransition(TEAM_ID, List.of()).supporterUserIds();

        assertThat(removed).containsExactly(21L, 22L, 23L);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        MembershipsBulkEndedEvent event = (MembershipsBulkEndedEvent) events.getValue();
        assertThat(event.scopeType()).isEqualTo("TEAM");
        assertThat(event.scopeId()).isEqualTo(TEAM_ID);
        assertThat(event.reason()).isEqualTo(MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION);
        assertThat(event.ended()).extracting(MembershipsBulkEndedEvent.EndedMembership::userId)
                .containsExactly(21L, 22L, 23L);
        assertThat(event.ended()).extracting(MembershipsBulkEndedEvent.EndedMembership::membershipId)
                .containsExactly(101L, 102L, 103L);
        verify(memberPositionRepository).endCurrentOfActiveMembershipsByScopeAndRoleKind(
                eq(ScopeType.TEAM), eq(TEAM_ID), eq(RoleKind.SUPPORTER), any());
    }

    @Test
    @DisplayName("在籍サポーターがいなければ何も更新せずイベントも出さない")
    void サポーターがいなければ何もしない() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.of());

        MembersOnlyTransitionMembershipService.Result result = service.endForMembersOnlyTransition(TEAM_ID, List.of());
        assertThat(result.supporterUserIds()).isEmpty();
        assertThat(result.guestMemberUserIds()).isEmpty();
        verifyNoInteractions(memberPositionRepository, eventPublisher);
    }

    @Test
    @DisplayName("ロックした行数と終了件数がずれたら止める（後始末と通知の宛先をずらさない）")
    void 件数がずれたら止める() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.<Object[]>of(new Object[]{101L, 21L}));
        given(membershipRepository.endActiveByScopeAndRoleKind(any(), any(), any(), any(), any(), any())).willReturn(2);

        assertThatThrownBy(() -> service.endForMembersOnlyTransition(TEAM_ID, List.of()))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("GUEST の割当が作った在籍（role_kind=MEMBER）もサポーターと一緒に終え、MembershipsBulkEndedEvent は 1 件")
    void GUEST由来の在籍も終える() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.<Object[]>of(new Object[]{101L, 21L}));
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndUserIds(eq("TEAM"), eq(TEAM_ID), eq(List.of(31L, 32L))))
                .willReturn(List.<Object[]>of(new Object[]{201L, 31L}));
        given(membershipRepository.endActiveByScopeAndRoleKind(any(), any(), any(), any(), any(), any())).willReturn(1);
        given(membershipRepository.endActiveByIds(eq(List.of(201L)), eq(LeaveReason.REMOVED),
                eq(EffortShareDisposition.REVOKED), any())).willReturn(1);

        MembersOnlyTransitionMembershipService.Result result =
                service.endForMembersOnlyTransition(TEAM_ID, List.of(31L, 32L));

        assertThat(result.supporterUserIds()).containsExactly(21L);
        assertThat(result.guestMemberUserIds()).as("在籍の無い GUEST（32）は含めない").containsExactly(31L);
        verify(memberPositionRepository).endCurrentByMembershipIds(eq(List.of(201L)), any());
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        assertThat(((MembershipsBulkEndedEvent) events.getValue()).ended())
                .extracting(MembershipsBulkEndedEvent.EndedMembership::membershipId).containsExactly(101L, 201L);
    }

    @Test
    @DisplayName("匿名化済み（user_id NULL）の在籍サポーター行も終了の対象に含め、利用者 ID が要るイベント・戻り値からだけ除く（NPE で全体をロールバックしない）")
    void 匿名化済みの在籍行も終える() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.of(new Object[]{101L, null}, new Object[]{102L, 22L}));
        given(membershipRepository.endActiveByScopeAndRoleKind(any(), any(), any(), any(), any(), any())).willReturn(2);

        MembersOnlyTransitionMembershipService.Result result = service.endForMembersOnlyTransition(TEAM_ID, List.of());

        assertThat(result.supporterUserIds()).containsExactly(22L);
        assertThat(result.endedSupporterMemberships()).as("応答に使う終えたサポーター在籍の数は匿名化済みの行も数える").isEqualTo(2);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        assertThat(((MembershipsBulkEndedEvent) events.getValue()).ended())
                .extracting(MembershipsBulkEndedEvent.EndedMembership::membershipId).containsExactly(102L);
    }

    @Test
    @DisplayName("匿名化済みの行だけなら在籍は終えるがイベントは出さない")
    void 匿名化済みの行だけならイベントなし() {
        given(membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind("TEAM", TEAM_ID, "SUPPORTER"))
                .willReturn(List.<Object[]>of(new Object[]{101L, null}));
        given(membershipRepository.endActiveByScopeAndRoleKind(any(), any(), any(), any(), any(), any())).willReturn(1);

        assertThat(service.endForMembersOnlyTransition(TEAM_ID, List.of()).supporterUserIds()).isEmpty();
        verify(membershipRepository).endActiveByScopeAndRoleKind(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(eventPublisher);
    }
}
