package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.ReactionResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.role.service.MembershipInviteService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link ChatMessagePresenter} の単体テスト（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>在籍の判定そのものは {@code ScopedAuthorResolverIT}、応答の契約は {@code ChatNanashiSenderContractIT} が実 DB で固定する。
 * ここでは種別ごとの解決の振り分け・まとめて 1 回の解決・閲覧者別の印・失敗時に本名へ倒さないことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatMessagePresenter 単体テスト")
class ChatMessagePresenterTest {

    private static final Long SENDER_ID = 100L;
    private static final Long OTHER_USER_ID = 200L;

    @Mock private ScopedAuthorResolver scopedAuthorResolver;
    @Mock private NameResolverService nameResolver;
    @Mock private ChatMessageRepository messageRepository;
    @Mock private MembershipInviteService membershipInviteService;

    @InjectMocks private ChatMessagePresenter presenter;

    private static ChatChannelEntity channel(ChannelType type, Long id) {
        ChatChannelEntity ch = ChatChannelEntity.builder().channelType(type)
                .teamId(type.name().startsWith("TEAM") ? 1L : null)
                .organizationId(type.name().startsWith("ORG") ? 2L : null).build();
        ReflectionTestUtils.setField(ch, "id", id);
        return ch;
    }

    private static MessageResponse raw(Long id, Long channelId, Long senderId, List<ReactionResponse> reactions) {
        return MessageResponse.builder().id(id).channelId(channelId).senderId(senderId).messageType("TEXT")
                .engagement(new MessageResponse.MessageEngagementDto(0, reactions.size(), false, List.of(), reactions))
                .build();
    }

    @Test
    @DisplayName("DM（第1弾の外）は従来どおり: 表示名・アバターを各1回で引き、引けなければ「ユーザー」")
    void DMは従来どおり() {
        ChatChannelEntity dm = channel(ChannelType.DM, 1L);
        given(nameResolver.resolveUserDisplayNames(any())).willReturn(Map.of(SENDER_ID, "山田太郎"));
        given(nameResolver.resolveUserAvatarUrls(any())).willReturn(Map.of(SENDER_ID, "https://cdn.example/a.png"));

        List<MessageResponse> out = presenter.forViewer(dm, List.of(
                raw(1L, 1L, SENDER_ID, List.of()), raw(2L, 1L, OTHER_USER_ID, List.of()), raw(3L, 1L, SENDER_ID,
                        List.of())), new ChatMessagePresenter.Viewer(SENDER_ID, false));

        assertThat(out.get(0).getSender().displayName()).isEqualTo("山田太郎");
        assertThat(out.get(0).getSender().avatarUrl()).isEqualTo("https://cdn.example/a.png");
        assertThat(out.get(0).getSender().anonymous()).isFalse();
        assertThat(out.get(1).getSender().displayName()).isEqualTo("ユーザー");
        assertThat(out.get(1).getSenderId()).isEqualTo(OTHER_USER_ID);
        verify(nameResolver, times(1)).resolveUserDisplayNames(any());
        verify(nameResolver, times(1)).resolveUserAvatarUrls(any());
        verify(scopedAuthorResolver, never()).resolve(any(), any());
    }

    @Test
    @DisplayName("TEAM チャンネル: 在籍していない送信者・リアクションの人は名無し（ID も null）。解決はまとめて1回")
    void TEAMは在籍で名無しを決める() {
        ChatChannelEntity team = channel(ChannelType.TEAM_PUBLIC, 1L);
        given(scopedAuthorResolver.resolve(any(), any())).willReturn(AuthorDirectory.empty());
        ReactionResponse reaction = new ReactionResponse(9L, 1L, OTHER_USER_ID, "👍", null);

        MessageResponse out = presenter.forViewer(team, List.of(raw(1L, 1L, SENDER_ID, List.of(reaction))),
                new ChatMessagePresenter.Viewer(OTHER_USER_ID, false)).get(0);

        assertThat(out.getSenderId()).isNull();
        assertThat(out.getSender().anonymous()).isTrue();
        assertThat(out.getSender().id()).isNull();
        assertThat(out.getSender().displayName()).isNull();
        assertThat(out.getEngagement().reactions().get(0).getUserId()).isNull();
        verify(scopedAuthorResolver, times(1)).resolve(any(), any());
        verify(nameResolver, never()).resolveUserDisplayNames(any());
    }

    @Test
    @DisplayName("閲覧者別の印: 本人は isMine=canEdit=canDelete=true、モデレーション権限者は canDelete のみ true")
    void 閲覧者別の印() {
        ChatChannelEntity team = channel(ChannelType.TEAM_PUBLIC, 1L);
        given(scopedAuthorResolver.resolve(any(), any())).willReturn(AuthorDirectory.empty());
        MessageResponse message = raw(1L, 1L, SENDER_ID, List.of());

        MessageResponse self = presenter.forViewer(team, message, new ChatMessagePresenter.Viewer(SENDER_ID, false));
        MessageResponse moderator = presenter.forViewer(team, message,
                new ChatMessagePresenter.Viewer(OTHER_USER_ID, true));
        MessageResponse member = presenter.forViewer(team, message,
                new ChatMessagePresenter.Viewer(OTHER_USER_ID, false));

        assertThat(List.of(self.getIsMine(), self.getCanEdit(), self.getCanDelete())).containsOnly(true);
        assertThat(List.of(moderator.getIsMine(), moderator.getCanEdit())).containsOnly(false);
        assertThat(moderator.getCanDelete()).isTrue();
        assertThat(List.of(member.getIsMine(), member.getCanEdit(), member.getCanDelete())).containsOnly(false);
    }

    @Test
    @DisplayName("配信用は閲覧者別の印を載せない")
    void 配信用は印なし() {
        ChatChannelEntity team = channel(ChannelType.TEAM_PUBLIC, 1L);
        given(scopedAuthorResolver.resolve(any(), any())).willReturn(AuthorDirectory.empty());

        MessageResponse out = presenter.forBroadcast(team, raw(1L, 1L, SENDER_ID, List.of()));

        assertThat(out.getIsMine()).isNull();
        assertThat(out.getCanEdit()).isNull();
        assertThat(out.getCanDelete()).isNull();
    }

    @Test
    @DisplayName("判定の例外は握りつぶさず上へ投げる（本名へ倒さない）")
    void 判定の例外は投げる() {
        ChatChannelEntity team = channel(ChannelType.TEAM_PUBLIC, 1L);
        given(scopedAuthorResolver.resolve(any(), any())).willThrow(new IllegalStateException("判定失敗"));

        assertThatThrownBy(() -> presenter.forBroadcast(team, raw(1L, 1L, SENDER_ID, List.of())))
                .isInstanceOf(IllegalStateException.class);
        verify(nameResolver, never()).resolveUserDisplayNames(any());
    }
}
