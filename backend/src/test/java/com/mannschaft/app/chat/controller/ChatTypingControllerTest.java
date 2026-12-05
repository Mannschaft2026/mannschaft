package com.mannschaft.app.chat.controller;

import com.mannschaft.app.chat.dto.ChatMessageBroadcast;
import com.mannschaft.app.chat.dto.WsTypingRequest;
import com.mannschaft.app.chat.ws.ChatChannelStompAccess;
import com.mannschaft.app.common.NameResolverService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.HashMap;
import java.util.Map;
import java.util.List;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ChatTypingController} の単体テスト。入力中通知は、購読認可と同じ述語（{@link ChatChannelStompAccess}）で
 * 送信者がチャネルへ触れてよいと判定されたときだけ配信する（設計書 websocket_external_broker_valkey.md §2.7）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatTypingController: 入力中通知の所属検査")
class ChatTypingControllerTest {

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @Mock
    private NameResolverService nameResolverService;

    @Mock
    private ChatChannelStompAccess chatChannelStompAccess;

    @InjectMocks
    private ChatTypingController controller;

    private static SimpMessageHeaderAccessor session(Long userId) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        Map<String, Object> attributes = new HashMap<>();
        if (userId != null) {
            attributes.put("userId", userId);
        }
        accessor.setSessionAttributes(attributes);
        return accessor;
    }

    @Test
    @DisplayName("メンバー（ALLOWED）の入力中通知はチャネルへ配信する")
    void メンバーは配信する() {
        when(chatChannelStompAccess.decide(5L, 77L)).thenReturn(ChatChannelStompAccess.Decision.ALLOWED);
        when(nameResolverService.resolveUserDisplayNames(List.of(77L))).thenReturn(Map.of(77L, "たろう"));

        controller.handleTyping(new WsTypingRequest(5L), session(77L));

        verify(messagingTemplate).convertAndSend(eq("/topic/channels/5"), argThat((Object sent) ->
                sent instanceof ChatMessageBroadcast broadcast
                        && broadcast.toString().contains("たろう") && broadcast.toString().contains("77")));
    }

    @ParameterizedTest
    @EnumSource(value = ChatChannelStompAccess.Decision.class, names = {"NOT_MEMBER", "NOT_FOUND", "UNAUTHENTICATED"})
    @DisplayName("非メンバー・不在チャネルなど ALLOWED 以外は配信しない")
    void 許可以外は配信しない(ChatChannelStompAccess.Decision decision) {
        when(chatChannelStompAccess.decide(5L, 88L)).thenReturn(decision);

        controller.handleTyping(new WsTypingRequest(5L), session(88L));

        verifyNoInteractions(messagingTemplate, nameResolverService);
    }

    @Test
    @DisplayName("未認証（userId なし）は判定にも進まず配信しない")
    void 未認証は配信しない() {
        controller.handleTyping(new WsTypingRequest(5L), session(null));

        verifyNoInteractions(messagingTemplate, nameResolverService, chatChannelStompAccess);
    }

    @Test
    @DisplayName("channelId なしは配信しない")
    void チャネル指定なしは配信しない() {
        controller.handleTyping(new WsTypingRequest(null), session(77L));

        verifyNoInteractions(messagingTemplate, chatChannelStompAccess);
    }
}
