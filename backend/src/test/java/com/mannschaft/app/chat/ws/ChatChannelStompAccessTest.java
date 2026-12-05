package com.mannschaft.app.chat.ws;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ChatChannelStompAccess} の単体テスト（購読認可と入力中通知で共有する述語）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatChannelStompAccess: STOMP 経路のチャネル接触判定")
class ChatChannelStompAccessTest {

    @Mock
    private ChatChannelRepository chatChannelRepository;

    @Mock
    private ChatChannelMemberRepository chatChannelMemberRepository;

    @InjectMocks
    private ChatChannelStompAccess access;

    private ChatChannelEntity channel(ChannelType type, LocalDateTime deletedAt) {
        ChatChannelEntity entity = mock(ChatChannelEntity.class);
        when(entity.getDeletedAt()).thenReturn(deletedAt);
        if (deletedAt == null) {
            when(entity.getChannelType()).thenReturn(type);
        }
        when(chatChannelRepository.findById(5L)).thenReturn(Optional.of(entity));
        return entity;
    }

    @Test
    @DisplayName("未認証はリポジトリを引かず UNAUTHENTICATED")
    void 未認証() {
        assertThat(access.decide(5L, null)).isEqualTo(ChatChannelStompAccess.Decision.UNAUTHENTICATED);
        verifyNoInteractions(chatChannelRepository, chatChannelMemberRepository);
    }

    @Test
    @DisplayName("不在は NOT_FOUND")
    void 不在() {
        when(chatChannelRepository.findById(5L)).thenReturn(Optional.empty());
        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.NOT_FOUND);
    }

    @Test
    @DisplayName("論理削除済みは NOT_FOUND")
    void 削除済み() {
        channel(ChannelType.TEAM_PRIVATE, LocalDateTime.now());
        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.NOT_FOUND);
    }

    @Test
    @DisplayName("メンバーシップ制でメンバーは ALLOWED、非メンバーは NOT_MEMBER")
    void メンバーシップ制() {
        channel(ChannelType.GROUP_DM, null);
        when(chatChannelMemberRepository.existsByChannelIdAndUserId(5L, 77L)).thenReturn(true);
        when(chatChannelMemberRepository.existsByChannelIdAndUserId(5L, 88L)).thenReturn(false);

        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.ALLOWED);
        assertThat(access.decide(5L, 88L)).isEqualTo(ChatChannelStompAccess.Decision.NOT_MEMBER);
    }

    @ParameterizedTest
    @EnumSource(value = ChannelType.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"TEAM_PUBLIC", "TEAM_PRIVATE", "ORG_PUBLIC", "ORG_PRIVATE", "DM", "GROUP_DM"})
    @DisplayName("メンバー行を持たない種別は別ドメイン認可のため ALLOWED（メンバー表を引かない）")
    void メンバーシップ非依存種別(ChannelType type) {
        channel(type, null);
        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.ALLOWED);
        verifyNoInteractions(chatChannelMemberRepository);
    }
}
