package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.role.dto.InviteCardData;
import com.mannschaft.app.role.service.MembershipInviteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 一覧プレビューの招待カード文言の確定（トランザクションの外・CMP-261105-1507）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatInviteCardPreviewRefresher")
class ChatInviteCardPreviewRefresherTest {

    private static final Long CHANNEL_ID = 1L;

    private static final ChatChannelMutationScope.Snapshot SNAPSHOT = new ChatChannelMutationScope.Snapshot(
            CHANNEL_ID, new ChatChannelMutationScope(ChannelType.DM, null, null), 0);

    @Mock
    private ChatMessageService messageService;
    @Mock
    private MembershipInviteService membershipInviteService;
    @Mock
    private ScopeLifecycleLockService lifecycleLockService;
    @Mock
    private ChatChannelRepository channelRepository;

    private ChatInviteCardPreviewRefresher refresher;

    @BeforeEach
    void setUp() {
        refresher = new ChatInviteCardPreviewRefresher(messageService, membershipInviteService,
                new ChatChannelWriteTransaction(lifecycleLockService, channelRepository));
    }

    @Test
    @DisplayName("最新が招待カードなら、招待先名入りの文言で確定する")
    void 招待先名入りで確定する() {
        given(messageService.findLatestInviteCardPreviewTarget(CHANNEL_ID))
                .willReturn(Optional.of(new ChatMessageService.InviteCardPreviewTarget(10L, 77L, 100L)));
        given(membershipInviteService.resolveInviteCardData(77L, 100L))
                .willReturn(new InviteCardData(77L, "TEAM", 5L, "北陽SC ジュニア", "PENDING", false, null));

        refresher.refresh(SNAPSHOT);

        verify(messageService).applyInviteCardPreview(CHANNEL_ID, 10L, "北陽SC ジュニア への招待を送りました");
    }

    @Test
    @DisplayName("最新が招待カードでなければ、role を引かず何もしない")
    void 対象なしなら何もしない() {
        given(messageService.findLatestInviteCardPreviewTarget(CHANNEL_ID)).willReturn(Optional.empty());

        refresher.refresh(SNAPSHOT);

        verify(membershipInviteService, never()).resolveInviteCardData(anyLong(), any());
        verify(messageService, never()).applyInviteCardPreview(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("招待先を解決できなければ、暫定文言のまま上書きしない")
    void 解決できなければ上書きしない() {
        given(messageService.findLatestInviteCardPreviewTarget(CHANNEL_ID))
                .willReturn(Optional.of(new ChatMessageService.InviteCardPreviewTarget(10L, 77L, 100L)));
        given(membershipInviteService.resolveInviteCardData(77L, 100L)).willReturn(null);

        refresher.refresh(SNAPSHOT);

        verify(messageService, never()).applyInviteCardPreview(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("編集確定後に親削除が先行した場合はプレビューだけ見送る")
    void 親削除後は確定済みの操作に影響させない() {
        var scope = new ChatChannelMutationScope(ChannelType.TEAM_PUBLIC, 5L, null);
        var snapshot = new ChatChannelMutationScope.Snapshot(CHANNEL_ID, scope, 3);
        given(messageService.findLatestInviteCardPreviewTarget(CHANNEL_ID))
                .willReturn(Optional.of(new ChatMessageService.InviteCardPreviewTarget(10L, 77L, 100L)));
        given(membershipInviteService.resolveInviteCardData(77L, 100L))
                .willReturn(new InviteCardData(77L, "TEAM", 5L, "北陽SC ジュニア", "PENDING", false, null));
        willThrow(new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND)).given(lifecycleLockService)
                .lockAndCheckGeneration(ScopeLifecycleKind.TEAM, 5L, 3, ChatErrorCode.CHANNEL_NOT_FOUND);

        assertThatCode(() -> refresher.refresh(snapshot)).doesNotThrowAnyException();
        verify(messageService, never()).applyInviteCardPreview(anyLong(), anyLong(), anyString());
    }
}
