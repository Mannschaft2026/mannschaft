package com.mannschaft.app.team.service;

import com.mannschaft.app.chat.service.MembersOnlyTransitionChatService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.service.SharedFileLinkService;
import com.mannschaft.app.membership.service.MembersOnlyTransitionMembershipService;
import com.mannschaft.app.role.service.MembersOnlyTransitionRoleService;
import com.mannschaft.app.signage.service.SignageAccessTokenService;
import com.mannschaft.app.supporter.service.MembersOnlyTransitionSupporterService;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-T: {@link TeamVisibilityTransitionFacade} の単体テスト（確認必須・版照合・後始末の呼び分け・イベント 1 件）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 TeamVisibilityTransitionFacade 単体テスト")
class TeamVisibilityTransitionFacadeTest {

    private static final Long TEAM_ID = 10L;
    private static final Long ACTOR = 1L;

    @Mock private TeamRepository teamRepository;
    @Mock private TeamService teamService;
    @Mock private MembersOnlyTransitionMembershipService membershipTransition;
    @Mock private MembersOnlyTransitionRoleService roleTransition;
    @Mock private MembersOnlyTransitionSupporterService supporterTransition;
    @Mock private MembersOnlyTransitionChatService chatTransition;
    @Mock private SharedFileLinkService sharedFileLinkService;
    @Mock private SignageAccessTokenService signageAccessTokenService;
    @Mock private ApplicationEventPublisher eventPublisher;

    @InjectMocks
    private TeamVisibilityTransitionFacade facade;

    private TeamEntity team(TeamEntity.Visibility visibility, long version) {
        TeamEntity team = TeamEntity.builder().name("試練").slug("shiren").visibility(visibility).supporterEnabled(true)
                .build();
        ReflectionTestUtils.setField(team, "id", TEAM_ID);
        ReflectionTestUtils.setField(team, "version", version);
        return team;
    }

    private static UpdateTeamRequest request(String visibility, Boolean confirm, long version) {
        UpdateTeamRequest req = new UpdateTeamRequest();
        req.setVisibility(visibility);
        req.setConfirmSupporterRemoval(confirm);
        req.setVersion(version);
        return req;
    }

    private static ApiResponse<TeamResponse> response() {
        return ApiResponse.of(TeamResponse.builder().slug("shiren")
                .basicInfo(new TeamResponse.TeamBasicInfoDto("試練", null, null, null)).build());
    }

    @Test
    @DisplayName("AC-0159-52: 確認無し・false の公開→非公開は TEAM_074 で後始末も更新もしない")
    void 確認なしはTEAM_074() {
        for (Boolean confirm : new Boolean[]{null, Boolean.FALSE}) {
            given(teamRepository.findByIdForUpdate(TEAM_ID))
                    .willReturn(Optional.of(team(TeamEntity.Visibility.SUPPORTERS_AND_ABOVE, 3L)));

            assertThatThrownBy(() -> facade.updateTeam(TEAM_ID, request("MEMBERS_AND_ABOVE", confirm, 3L), ACTOR))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(TeamErrorCode.TEAM_074);
        }
        verifyNoInteractions(membershipTransition, roleTransition, supporterTransition, sharedFileLinkService,
                signageAccessTokenService, eventPublisher);
        verify(teamService, never()).updateTeam(any(), any());
    }

    @Test
    @DisplayName("AC-0159-56: 公開範囲を変える PATCH の古い version は楽観ロック競合（後始末も更新もしない）")
    void 古いversionは楽観ロック競合() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.SUPPORTERS_AND_ABOVE, 4L)));

        assertThatThrownBy(() -> facade.updateTeam(TEAM_ID, request("MEMBERS_AND_ABOVE", true, 3L), ACTOR))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);
        verifyNoInteractions(membershipTransition, roleTransition, supporterTransition, eventPublisher);
        verify(teamService, never()).updateTeam(any(), any());
    }

    @Test
    @DisplayName("AC-0159-53: 了承した公開→非公開は後始末を 1 回ずつ呼び、TeamMembersOnlyTransitionedEvent を 1 件だけ発行し実数を返す")
    void 了承した非公開化は後始末とイベント1件() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.PUBLIC, 3L)));
        given(roleTransition.findGuestUserIds(TEAM_ID)).willReturn(List.of(31L));
        given(membershipTransition.endForMembersOnlyTransition(TEAM_ID, List.of(31L)))
                .willReturn(new MembersOnlyTransitionMembershipService.Result(List.of(21L, 22L, 23L), List.of(31L)));
        given(roleTransition.cleanUpForMembersOnlyTransition(eq(TEAM_ID), any()))
                .willReturn(new MembersOnlyTransitionRoleService.Result(List.of(31L), 1));
        // 公開範囲の書き換え前に数えるので、遷移先の公開範囲を明示して数える（PR-ALIC-BE）
        given(teamRepository.countLiveMembersAs(TEAM_ID, "MEMBERS_AND_ABOVE")).willReturn(5L);
        given(supporterTransition.rejectPendingApplications(TEAM_ID)).willReturn(2);
        UpdateTeamRequest req = request("MEMBERS_AND_ABOVE", true, 3L);
        given(teamService.updateTeam(TEAM_ID, req)).willReturn(response());

        TeamResponse body = facade.updateTeam(TEAM_ID, req, ACTOR).getData();

        assertThat(body.getVisibilityTransition())
                .isEqualTo(new TeamResponse.TeamVisibilityTransitionDto(3, 1, 2, 1));
        verify(sharedFileLinkService).deactivateLinksForTeam(TEAM_ID);
        verify(chatTransition).revokeTeamChannelMemberships(TEAM_ID, List.of(21L, 22L, 23L));
        verify(chatTransition).revokeTeamChannelMemberships(TEAM_ID, List.of(31L));
        // role 側にはサポーターだけを渡す（在籍付き GUEST は role 側が GUEST の区分として掃除する。AC-0159-106）
        verify(roleTransition).cleanUpForMembersOnlyTransition(TEAM_ID, List.of(21L, 22L, 23L));
        verify(teamRepository).setMemberCount(TEAM_ID, 5L);
        verify(signageAccessTokenService).deactivateTokensForTeam(TEAM_ID);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        TeamMembersOnlyTransitionedEvent event = (TeamMembersOnlyTransitionedEvent) events.getValue();
        assertThat(event.removedSupporterUserIds()).containsExactly(21L, 22L, 23L);
        assertThat(event.removedGuestUserIds()).containsExactly(31L);
        assertThat(event.teamSlug()).isEqualTo("shiren");
        assertThat(event.actorUserId()).isEqualTo(ACTOR);
    }

    @Test
    @DisplayName("AC-0159-53: 応答の removedSupporters は通知の宛先の数ではなく、実際に終えたサポーター在籍の数（匿名化済みの行も含む）")
    void 応答の外したサポーター数は終えた在籍数() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.PUBLIC, 3L)));
        given(roleTransition.findGuestUserIds(TEAM_ID)).willReturn(List.of());
        given(membershipTransition.endForMembersOnlyTransition(TEAM_ID, List.of()))
                .willReturn(new MembersOnlyTransitionMembershipService.Result(List.of(21L), List.of(), 3));
        given(roleTransition.cleanUpForMembersOnlyTransition(eq(TEAM_ID), any()))
                .willReturn(new MembersOnlyTransitionRoleService.Result(List.of(), 0));
        UpdateTeamRequest req = request("MEMBERS_AND_ABOVE", true, 3L);
        given(teamService.updateTeam(TEAM_ID, req)).willReturn(response());

        TeamResponse body = facade.updateTeam(TEAM_ID, req, ACTOR).getData();

        assertThat(body.getVisibilityTransition().removedSupporters()).isEqualTo(3);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        assertThat(((TeamMembersOnlyTransitionedEvent) events.getValue()).removedSupporterUserIds()).containsExactly(21L);
    }

    @Test
    @DisplayName("AC-0159-57/58: 非公開チームの名前だけの更新・非公開→公開は確認不要で後始末しない（visibilityTransition は null）")
    void 遷移しない更新は後始末しない() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.MEMBERS_AND_ABOVE, 3L)));
        UpdateTeamRequest nameOnly = new UpdateTeamRequest();
        nameOnly.setName("新しい名前");
        nameOnly.setVersion(1L);
        given(teamService.updateTeam(TEAM_ID, nameOnly)).willReturn(response());
        UpdateTeamRequest toPublic = request("SUPPORTERS_AND_ABOVE", null, 3L);
        given(teamService.updateTeam(TEAM_ID, toPublic)).willReturn(response());

        assertThat(facade.updateTeam(TEAM_ID, nameOnly, ACTOR).getData().getVisibilityTransition()).isNull();
        assertThat(facade.updateTeam(TEAM_ID, toPublic, ACTOR).getData().getVisibilityTransition()).isNull();
        // 在籍数の再集計は公開範囲がメンバー限定の境界をまたいだ 1 回だけ（名前だけの更新では数えない）
        verify(teamRepository, times(1)).countLiveMembersAs(eq(TEAM_ID), any());

        verifyNoInteractions(membershipTransition, roleTransition, supporterTransition, sharedFileLinkService,
                signageAccessTokenService, eventPublisher);
    }

    @Test
    @DisplayName("PR-ALIC-BE: 非公開→公開は、遷移先の公開範囲で在籍数を数え直す（非公開の間に除いたロールだけの人を戻す）")
    void 再公開は遷移先の公開範囲で在籍数を数え直す() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.MEMBERS_AND_ABOVE, 3L)));
        given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team(TeamEntity.Visibility.PUBLIC, 4L)));
        given(teamRepository.countLiveMembersAs(TEAM_ID, "PUBLIC")).willReturn(6L);
        UpdateTeamRequest req = request("PUBLIC", null, 3L);
        given(teamService.updateTeam(TEAM_ID, req)).willReturn(response());

        facade.updateTeam(TEAM_ID, req, ACTOR);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(teamService, teamRepository);
        order.verify(teamRepository).setMemberCount(TEAM_ID, 6L);
        order.verify(teamService).updateTeam(TEAM_ID, req);
        verifyNoInteractions(membershipTransition, roleTransition, supporterTransition, eventPublisher);
    }

    @Test
    @DisplayName("AC-0159-50: 確認が要らない遷移の事前問い合わせは数えない（各 0・requiresConfirmation=false）")
    void 確認が要らない事前問い合わせは数えない() {
        given(teamRepository.findById(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.MEMBERS_AND_ABOVE, 5L)));

        var preview = facade.preview(TEAM_ID, "MEMBERS_AND_ABOVE");

        assertThat(preview.requiresConfirmation()).isFalse();
        assertThat(preview.supportersToRemove()).isZero();
        assertThat(preview.version()).isEqualTo(5L);
        verifyNoInteractions(membershipTransition, roleTransition, supporterTransition);
    }

    @Test
    @DisplayName("外した人が 0 人の非公開化でも TeamMembersOnlyTransitionedEvent を 1 件発行する（遷移を契機にする後始末の入口）")
    void 外した人が0人でも遷移イベントを発行する() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.SUPPORTERS_AND_ABOVE, 3L)));
        given(roleTransition.findGuestUserIds(TEAM_ID)).willReturn(List.of());
        given(membershipTransition.endForMembersOnlyTransition(TEAM_ID, List.of()))
                .willReturn(new MembersOnlyTransitionMembershipService.Result(List.of(), List.of()));
        given(roleTransition.cleanUpForMembersOnlyTransition(eq(TEAM_ID), any()))
                .willReturn(new MembersOnlyTransitionRoleService.Result(List.of(), 0));
        UpdateTeamRequest req = request("MEMBERS_AND_ABOVE", true, 3L);
        given(teamService.updateTeam(TEAM_ID, req)).willReturn(response());

        facade.updateTeam(TEAM_ID, req, ACTOR);

        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(events.capture());
        TeamMembersOnlyTransitionedEvent event = (TeamMembersOnlyTransitionedEvent) events.getValue();
        assertThat(event.teamId()).isEqualTo(TEAM_ID);
        assertThat(event.removedSupporterUserIds()).isEmpty();
        assertThat(event.removedGuestUserIds()).isEmpty();
    }

    @Test
    @DisplayName("PATCH の応答の metadata.version は flush 後の確定した版（応答の版で続けて公開範囲を変えても 409 にならない）")
    void 応答の版はflush後の版() {
        given(teamRepository.findByIdForUpdate(TEAM_ID))
                .willReturn(Optional.of(team(TeamEntity.Visibility.MEMBERS_AND_ABOVE, 3L)));
        given(teamRepository.findById(TEAM_ID)).willReturn(Optional.of(team(TeamEntity.Visibility.PUBLIC, 4L)));
        UpdateTeamRequest req = request("PUBLIC", null, 3L);
        given(teamService.updateTeam(TEAM_ID, req)).willReturn(ApiResponse.of(TeamResponse.builder().slug("shiren")
                .metadata(new TeamResponse.TeamMetadataDto(3L, 2, null, null, null)).build()));

        TeamResponse body = facade.updateTeam(TEAM_ID, req, ACTOR).getData();

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(teamService, teamRepository);
        order.verify(teamService).updateTeam(TEAM_ID, req);
        order.verify(teamRepository).flush();
        assertThat(body.getMetadata().version()).isEqualTo(4L);
        assertThat(body.getMetadata().memberCount()).isEqualTo(2);
    }
}
