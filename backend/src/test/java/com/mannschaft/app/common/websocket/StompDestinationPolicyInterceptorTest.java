package com.mannschaft.app.common.websocket;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link StompDestinationPolicyInterceptor} の単体テスト。
 *
 * <p>クライアント由来のサーバ専用コマンド（MESSAGE 等）は拒否し、配信型は SEND かつ {@code /app/} 宛てのみ、
 * SUBSCRIBE は正規形かつ許可リストの宛先のみを通すこと
 * （設計書 websocket_external_broker_valkey.md §2.7）。実接続での攻撃不成立は
 * {@code StompClientSendAndWildcardSubscribeAuthzIntegrationTest} が担う。</p>
 */
@DisplayName("STOMP 宛先ポリシー（SEND の /app 限定・SUBSCRIBE の許可リスト）UT")
class StompDestinationPolicyInterceptorTest {

    private static final String MATCH_ID = "01890000-0000-7000-8000-000000000001";

    private final StompDestinationPolicyInterceptor interceptor = new StompDestinationPolicyInterceptor();

    private final MessageChannel channel = Mockito.mock(MessageChannel.class);

    private static Message<byte[]> frame(StompCommand command, String destination) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        if (destination != null) {
            accessor.setDestination(destination);
        }
        accessor.setSessionAttributes(new HashMap<>());
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private void assertRejected(StompCommand command, String destination, StompErrorCode expected) {
        Message<byte[]> message = frame(command, destination);
        assertThatThrownBy(() -> interceptor.preSend(message, channel))
                .as("%s %s", command, destination)
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }

    private void assertPassed(StompCommand command, String destination) {
        Message<byte[]> message = frame(command, destination);
        assertThat(interceptor.preSend(message, channel)).as("%s %s", command, destination).isSameAs(message);
    }

    @Nested
    @DisplayName("SEND")
    class Send {

        @ParameterizedTest
        @ValueSource(strings = {
                "/app/chat.typing",
                "/app/chat.send",
                "/app/villages/01890000-0000-7000-8000-000000000001/lobby/presence/join"})
        @DisplayName("/app/ 宛て（アプリのメッセージハンドラ）は通す")
        void app宛ては通す(String destination) {
            assertPassed(StompCommand.SEND, destination);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "/topic/channels/1",
                "/topic/corkboard/1",
                "/topic/signage/1/update",
                "/queue/notifications",
                "/queue/notifications-userabc",
                "/user/990201/queue/notifications",
                "/user/queue/notifications",
                "/user/queue/chat-unread",
                "/topic/channels/*",
                "/app",
                "app/chat.typing",
                "/apps/chat.typing",
                "/other"})
        @DisplayName("ブローカー宛て・/app/ 以外は形を問わず FORBIDDEN（偽メッセージ注入の封止）")
        void ブローカー宛てはFORBIDDEN(String destination) {
            assertRejected(StompCommand.SEND, destination, StompErrorCode.FORBIDDEN);
        }

        @Test
        @DisplayName("宛先なしは INVALID_DESTINATION")
        void 宛先なしはINVALID() {
            assertRejected(StompCommand.SEND, null, StompErrorCode.INVALID_DESTINATION);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/app/../topic/channels/1", "/app//chat.typing", "/app/chat.typing/", "/app/*",
                "/app/./chat.typing", "/app/chat typing"})
        @DisplayName("正規形でない /app/ 宛ては INVALID_DESTINATION")
        void 非正規形のapp宛てはINVALID(String destination) {
            assertRejected(StompCommand.SEND, destination, StompErrorCode.INVALID_DESTINATION);
        }
    }

    @Nested
    @DisplayName("SUBSCRIBE")
    class Subscribe {

        @ParameterizedTest
        @ValueSource(strings = {
                "/topic/channels/12",
                "/topic/channels/12/events",
                "/topic/corkboard/34",
                "/topic/matches/" + MATCH_ID + "/live",
                "/topic/teams/7/emergency-closures/8/confirmations",
                "/topic/villages/" + MATCH_ID + "/lobby/presence",
                "/topic/signage/5/emergency",
                "/topic/signage/5/update",
                "/user/queue/notifications",
                "/user/queue/errors",
                "/user/queue/chat-unread"})
        @DisplayName("実在の配信先（許可リスト）は通す")
        void 許可リストは通す(String destination) {
            assertPassed(StompCommand.SUBSCRIBE, destination);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                // ワイルドカード（AntPathMatcher のパターン購読）
                "/topic/**", "/topic/*", "/topic/channels/*", "/topic/channels/**", "/topic/channels/1?",
                "/topic/matches/*/live", "/topic/teams/*/emergency-closures/*/confirmations",
                "/topic/signage/**", "/topic/signage/{id}/update", "/user/queue/*", "/**", "/*",
                // /queue の直接購読（解決後のユーザー宛キューの盗聴）
                "/queue/**", "/queue/notifications", "/queue/notifications-userabc",
                "/queue/errors", "/queue/errors-userabc", "/user/990201/queue/errors",
                "/queue/chat-unread", "/user/990201/queue/chat-unread",
                // 非正規形
                "/topic//channels/1", "/topic/channels/1/", "/topic/channels/../corkboard/1", "/topic/./channels/1",
                "topic/channels/1", "/topic/channels/1 ", "/topic/channels/1\n",
                // 未知・形違い
                "/topic/internal/chat-unread", "/topic/unknown/1", "/topic/channels/abc", "/topic/channels", "/topic/matches/not-a-uuid/live",
                "/topic/signage/1/other", "/user/990201/queue/notifications", "/user/queue/other",
                "/app/chat.typing", "/", ""})
        @DisplayName("ワイルドカード・/queue 直接・非正規形・未知の宛先は INVALID_DESTINATION")
        void 許可リスト外はINVALID(String destination) {
            assertRejected(StompCommand.SUBSCRIBE, destination, StompErrorCode.INVALID_DESTINATION);
        }

        @Test
        @DisplayName("宛先なしは INVALID_DESTINATION")
        void 宛先なしはINVALID() {
            assertRejected(StompCommand.SUBSCRIBE, null, StompErrorCode.INVALID_DESTINATION);
        }
    }

    @Nested
    @DisplayName("サーバ専用コマンド（クライアントからの偽造）")
    class ServerOnlyCommand {

        @ParameterizedTest
        @EnumSource(value = StompCommand.class, names = {"MESSAGE", "CONNECTED", "RECEIPT", "ERROR"})
        @DisplayName("ブローカー・ユーザー宛て・/app/ 宛て・宛先なしのいずれでも FORBIDDEN")
        void サーバ専用コマンドはFORBIDDEN(StompCommand command) {
            for (String destination : new String[] {
                    "/topic/channels/1", "/user/990201/queue/notifications", "/queue/notifications-userabc",
                    "/topic/signage/1/update", "/app/chat.typing", null}) {
                assertRejected(command, destination, StompErrorCode.FORBIDDEN);
            }
        }

        @Test
        @DisplayName("全コマンドを分類し漏れが無い（サーバ専用は拒否、配信型・購読は検査、それ以外は素通し）")
        void 全コマンドの分類() {
            for (StompCommand command : StompCommand.values()) {
                boolean serverOnly = command == StompCommand.MESSAGE || command == StompCommand.CONNECTED
                        || command == StompCommand.RECEIPT || command == StompCommand.ERROR;
                boolean inspected = command == StompCommand.SEND || command == StompCommand.SUBSCRIBE;
                if (serverOnly) {
                    assertRejected(command, "/app/chat.typing", StompErrorCode.FORBIDDEN);
                } else if (inspected) {
                    assertRejected(command, "/topic/**",
                            command == StompCommand.SEND ? StompErrorCode.FORBIDDEN : StompErrorCode.INVALID_DESTINATION);
                } else {
                    assertPassed(command, "/topic/**");
                }
            }
        }
    }

    @Nested
    @DisplayName("判定はコマンドでなくメッセージ型（SimpMessageType）で行う")
    class ByMessageType {

        @Test
        @DisplayName("配信型（MESSAGE）なのにコマンドが SEND でないフレームは、/app/ 宛てでも FORBIDDEN")
        void SEND以外の配信型はFORBIDDEN() {
            SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
            accessor.setDestination("/app/chat.typing");
            accessor.setSessionAttributes(new HashMap<>());
            Message<byte[]> message = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());

            assertThatThrownBy(() -> interceptor.preSend(message, channel))
                    .isInstanceOfSatisfying(StompRejectedException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.FORBIDDEN));
        }

        @Test
        @DisplayName("コマンドの無い購読型（SUBSCRIBE）も許可リストで検査する")
        void コマンドの無い購読型も検査する() {
            SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.SUBSCRIBE);
            accessor.setDestination("/topic/**");
            accessor.setSessionAttributes(new HashMap<>());
            Message<byte[]> message = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());

            assertThatThrownBy(() -> interceptor.preSend(message, channel))
                    .isInstanceOfSatisfying(StompRejectedException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION));
        }
    }

    @ParameterizedTest
    @EnumSource(value = StompCommand.class, names = {"CONNECT", "STOMP", "UNSUBSCRIBE", "DISCONNECT", "ACK", "NACK",
            "BEGIN", "COMMIT", "ABORT"})
    @DisplayName("配信型・購読型でもサーバ専用でもないコマンドは対象外（素通し）")
    void その他のコマンドは素通し(StompCommand command) {
        assertPassed(command, "/topic/**");
    }

    @Test
    @DisplayName("許可リストのテンプレートは接頭辞定数との連結で書かれ、正規表現はテンプレートから作られる")
    void テンプレートから正規表現を作る() {
        assertThat(StompDestinationPolicyInterceptor.SUBSCRIBABLE_DESTINATIONS)
                .extracting(StompDestinationPolicyInterceptor.SubscribableDestination::template)
                .contains("/topic/channels/{id}", "/topic/matches/{uuid}/live", "/user/queue/notifications");
        assertThat(StompDestinationPolicyInterceptor.isSubscribable("/topic/channels/12")).isTrue();
        assertThat(StompDestinationPolicyInterceptor.isSubscribable("/topic/channels/{id}")).isFalse();
        assertThat(StompDestinationPolicyInterceptor.isSubscribable("/topic/channelsX12")).isFalse();
    }
}
