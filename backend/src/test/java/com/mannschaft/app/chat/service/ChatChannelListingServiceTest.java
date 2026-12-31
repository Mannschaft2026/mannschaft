package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.ChannelResponse;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatChannelListingService: 閉鎖中は範囲外種別を一覧から除く（A3-5）")
class ChatChannelListingServiceTest {

    private static final Long USER_ID = 1L;

    @Mock
    private ChatChannelService channelService;
    @Mock
    private ChatGroupDmDerivedNameResolver derivedNameResolver;
    @Mock
    private ExtendedScopeTypeGuard scopeTypeGuard;
    @Mock
    private ChatChannelAccessGuard channelAccessGuard;
    @InjectMocks
    private ChatChannelListingService service;

    private ChannelResponse channel(long id, String type) {
        return ChannelResponse.builder().id(id)
                .identity(new ChannelResponse.ChannelIdentityDto(type, null, null)).build();
    }

    @Test
    @DisplayName("閉鎖中: VILLAGE_LOBBY / EVENT_CHAT / TOURNAMENT_CHAT を除き、範囲内（TEAM_PUBLIC・DM）は残す")
    void 閉鎖中は範囲外を除く() {
        List<ChannelResponse> all = List.of(channel(1, "TEAM_PUBLIC"), channel(2, "VILLAGE_LOBBY"),
                channel(3, "EVENT_CHAT"), channel(4, "TOURNAMENT_CHAT"), channel(5, "DM"));
        given(channelService.listMyChannels(USER_ID)).willReturn(all);
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(derivedNameResolver.withDerivedNames(any(), eq(USER_ID))).willAnswer(inv -> inv.getArgument(0));

        List<ChannelResponse> result = service.listMyChannels(USER_ID);

        assertThat(result).extracting(ChannelResponse::getId).containsExactly(1L, 5L);
        verify(derivedNameResolver).withDerivedNames(any(), eq(USER_ID));
    }

    @Test
    @DisplayName("開放中: すべて残す")
    void 開放中は除かない() {
        List<ChannelResponse> all = List.of(channel(1, "TEAM_PUBLIC"), channel(2, "VILLAGE_LOBBY"));
        given(channelService.listMyChannels(USER_ID)).willReturn(all);
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(false);
        given(derivedNameResolver.withDerivedNames(any(), eq(USER_ID))).willAnswer(inv -> inv.getArgument(0));

        assertThat(service.listMyChannels(USER_ID)).hasSize(2);
    }
}
