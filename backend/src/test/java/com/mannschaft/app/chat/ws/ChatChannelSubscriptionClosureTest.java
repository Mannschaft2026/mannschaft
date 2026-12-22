package com.mannschaft.app.chat.ws;

import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * 範囲外チャンネル（村ロビー・イベント・大会）が閉鎖中のとき、閲覧できる人の STOMP 購読を
 * {@code FEATURE_DISABLED} で拒否する（陣 A3-5 検分対応 M-new1）。閲覧できない人は従来どおり {@code FORBIDDEN}。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatChannelSubscriptionInterceptor: 範囲外チャンネルの閉鎖（陣 A3-5）")
class ChatChannelSubscriptionClosureTest {

    @Mock
    private ChatChannelStompAccess access;
    @Mock
    private MessageChannel channel;

    private Message<?> subscribe(String destination, Long userId) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        accessor.setDestination(destination);
        accessor.setSubscriptionId("sub-1");
        Map<String, Object> attributes = new HashMap<>();
        if (userId != null) {
            attributes.put("userId", userId);
        }
        accessor.setSessionAttributes(attributes);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    @DisplayName("閉鎖中の範囲外チャンネルは FEATURE_DISABLED で購読を拒否する")
    void 閉鎖中はFEATURE_DISABLED() {
        given(access.decide(5L, 77L)).willReturn(ChatChannelStompAccess.Decision.CLOSED);

        assertThatThrownBy(() -> new ChatChannelSubscriptionInterceptor(access)
                .preSend(subscribe("/topic/channels/5", 77L), channel))
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.FEATURE_DISABLED));
    }

    @Test
    @DisplayName("閲覧できない人は従来どおり FORBIDDEN（閉鎖の有無で実在を漏らさない）")
    void 見えない人はFORBIDDEN() {
        given(access.decide(5L, 88L)).willReturn(ChatChannelStompAccess.Decision.DENIED);

        assertThatThrownBy(() -> new ChatChannelSubscriptionInterceptor(access)
                .preSend(subscribe("/topic/channels/5/events", 88L), channel))
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.FORBIDDEN));
    }

    @Test
    @DisplayName("開放中・範囲内は ALLOWED で購読が成立する")
    void 許可() {
        given(access.decide(5L, 77L)).willReturn(ChatChannelStompAccess.Decision.ALLOWED);

        Message<?> message = subscribe("/topic/channels/5", 77L);
        assertThat(new ChatChannelSubscriptionInterceptor(access).preSend(message, channel)).isSameAs(message);
    }
}
