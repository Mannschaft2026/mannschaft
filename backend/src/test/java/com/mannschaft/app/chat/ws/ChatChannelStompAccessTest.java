package com.mannschaft.app.chat.ws;

import com.mannschaft.app.chat.service.ChatChannelAccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ChatChannelStompAccess} の単体テスト（購読認可と入力中通知で共有する述語）。
 *
 * <p>閲覧可否は全種別について REST と同じ {@link ChatChannelAccessGuard#canViewChannel(long, Long)} へ委譲する。
 * 種別ごとの許可・拒否（REST と STOMP の述語一致）は {@code ChatChannelAccessGuardTest} の
 * {@code CanViewChannelMatchesRest} で検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatChannelStompAccess: STOMP 経路のチャネル接触判定")
class ChatChannelStompAccessTest {

    @Mock
    private ChatChannelAccessGuard chatChannelAccessGuard;

    @InjectMocks
    private ChatChannelStompAccess access;

    @Test
    @DisplayName("未認証は閲覧判定を引かず UNAUTHENTICATED")
    void 未認証() {
        assertThat(access.decide(5L, null)).isEqualTo(ChatChannelStompAccess.Decision.UNAUTHENTICATED);
        verifyNoInteractions(chatChannelAccessGuard);
    }

    @Test
    @DisplayName("REST と同じ閲覧判定が真なら ALLOWED")
    void 閲覧可() {
        when(chatChannelAccessGuard.canViewChannelOverStomp(5L, 77L)).thenReturn(true);
        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.ALLOWED);
    }

    @Test
    @DisplayName("REST と同じ閲覧判定が偽（非該当・不在・削除済み）なら DENIED")
    void 閲覧不可() {
        when(chatChannelAccessGuard.canViewChannelOverStomp(5L, 88L)).thenReturn(false);
        assertThat(access.decide(5L, 88L)).isEqualTo(ChatChannelStompAccess.Decision.DENIED);
    }

    @Test
    @DisplayName("A3-5: 閲覧できるが範囲外チャンネルが閉鎖中なら CLOSED（購読は FEATURE_DISABLED で拒否される）")
    void 閉鎖中は閲覧できる人にCLOSED() {
        when(chatChannelAccessGuard.canViewChannelOverStomp(5L, 77L)).thenReturn(true);
        when(chatChannelAccessGuard.isClosedForViewer(5L, 77L)).thenReturn(true);
        assertThat(access.decide(5L, 77L)).isEqualTo(ChatChannelStompAccess.Decision.CLOSED);
    }

    @Test
    @DisplayName("A3-5: 閲覧できない人には閉鎖中でも CLOSED ではなく DENIED（実在を漏らさない）")
    void 閉鎖中でも見えない人はDENIED() {
        when(chatChannelAccessGuard.canViewChannelOverStomp(5L, 88L)).thenReturn(false);
        assertThat(access.decide(5L, 88L)).isEqualTo(ChatChannelStompAccess.Decision.DENIED);
        verify(chatChannelAccessGuard, never()).isClosedForViewer(anyLong(), any());
    }
}
