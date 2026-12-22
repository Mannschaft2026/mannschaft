package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261124-0159 PR-SA 回帰: 非公開チームにサポーター在籍の SYSTEM_ADMIN は、チームの公開チャンネルへ従来どおり自己参加できない
 * （閲覧者本人の読み取り用の SYSTEM_ADMIN 免除（区分 (a)）を参加の資格へ広げない。F00 §20.2 規則 6）。
 * 実物の共通の門を {@link AccessControlService} のモックの上で動かす。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: チャンネルの自己参加資格に SYSTEM_ADMIN の上限免除を広げない")
class ChatSelfJoinSystemAdminCapTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER = 7L;

    @Mock private ChatChannelRepository channelRepository;
    @Mock private ChatChannelMemberRepository memberRepository;
    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;
    @Mock private com.mannschaft.app.tournament.service.TournamentContactSpaceAccessGate tournamentContactSpaceAccessGate;
    @Mock private com.mannschaft.app.event.service.EventScopeAccessGuard eventScopeAccessGuard;
    @Mock private com.mannschaft.app.village.service.PostingIdentityService postingIdentityService;
    @Mock private com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard scopeTypeGuard;

    @Test
    @DisplayName("サポーター在籍の SYSTEM_ADMIN はチーム公開チャンネルへ自己参加できない（拒否）")
    void サポーター在籍のSYSTEM_ADMINは自己参加できない() {
        ScopeContentAccessGate gate = new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
        ChatChannelAccessGuard guard = new ChatChannelAccessGuard(channelRepository, memberRepository,
                accessControlService, gate, tournamentContactSpaceAccessGate, eventScopeAccessGuard,
                postingIdentityService, scopeTypeGuard);
        given(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        given(accessControlService.isMember(USER, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isRegularMemberOrAbove(USER, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isSystemAdmin(USER)).willReturn(true);
        ChatChannelEntity channel = ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PUBLIC).teamId(TEAM_ID).name("テストチャンネル").build();
        ReflectionTestUtils.setField(channel, "id", 1L);

        assertThatThrownBy(() -> guard.requireSelfJoinable(channel, USER)).isInstanceOf(BusinessException.class);
        // 閲覧者本人の読み取り（区分 (a)）は従来どおり許可
        assertThat(gate.canAccessScopeContent(USER, TEAM_ID, "TEAM")).isTrue();
    }
}
