package com.mannschaft.app.admin.websocket;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.service.MaintenanceModeSnapshot;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.websocket.relay.WebSocketRelayConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** {@link MaintenanceStompSendInterceptor} の単体テスト。実接続での振る舞いは {@code MaintenanceModeWebSocketIT} が見る。 */
@DisplayName("MaintenanceStompSendInterceptor 単体テスト")
class MaintenanceStompSendInterceptorTest {

    private static final String SESSION_ID = "session-1";
    private static final long USER_ID = 42L;

    private final MaintenanceModeStateHolder stateHolder = mock(MaintenanceModeStateHolder.class);
    private final SimpMessagingTemplate messaging = mock(SimpMessagingTemplate.class);
    private final UserLocaleCache locales = mock(UserLocaleCache.class);
    private final MessageChannel channel = mock(MessageChannel.class);
    private MaintenanceStompSendInterceptor interceptor;

    @BeforeEach
    void setUp() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("stateHolder", stateHolder);
        beans.addBean("messaging", messaging);
        beans.addBean("locales", locales);
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        interceptor = new MaintenanceStompSendInterceptor(beans.getBeanProvider(MaintenanceModeStateHolder.class),
                beans.getBeanProvider(SimpMessagingTemplate.class), beans.getBeanProvider(UserLocaleCache.class), messages);
        given(locales.getLocale(USER_ID)).willReturn("en");
    }

    @Test
    @DisplayName("止めた送信のエラーは、送信元のセッションだけを宛先にし、他ノードへ中継しない印を付ける")
    void 送信元のセッションだけに知らせる() {
        given(stateHolder.current()).willReturn(state(SystemOperationMode.READ_ONLY));

        assertThat(interceptor.preSend(frame(StompCommand.SEND), channel)).isNull();

        ArgumentCaptor<Object> payload = ArgumentCaptor.captor();
        ArgumentCaptor<Map<String, Object>> headers = ArgumentCaptor.captor();
        verify(messaging).convertAndSendToUser(eq(SESSION_ID), eq("/queue/errors"), payload.capture(), headers.capture());
        ErrorResponse error = (ErrorResponse) payload.getValue();
        assertThat(error.getError().getCode()).isEqualTo("ADMIN_010");
        assertThat(error.getError().getMessage()).as("利用者の言語")
                .isEqualTo("The service is currently read-only. Please save or make changes after maintenance ends");
        assertThat(headers.getValue())
                .containsEntry(WebSocketRelayConstants.RELAY_MARKER_HEADER, true)
                .containsEntry(SimpMessageHeaderAccessor.SESSION_ID_HEADER, SESSION_ID);
    }

    @Test
    @DisplayName("知らせるのに失敗しても例外を投げず（接続を切らず）、送信は止めたままにする")
    void 知らせられなくても接続を切らない() {
        given(stateHolder.current()).willReturn(state(SystemOperationMode.MAINTENANCE));
        given(locales.getLocale(USER_ID)).willThrow(new DataAccessResourceFailureException("DB 停止中"));
        willThrow(new MessageDeliveryException("配信できない"))
                .given(messaging).convertAndSendToUser(anyString(), anyString(), any(), anyMap());

        assertThat(interceptor.preSend(frame(StompCommand.SEND), channel)).isNull();

        verify(messaging).convertAndSendToUser(eq(SESSION_ID), eq("/queue/errors"), any(), anyMap());
    }

    @ParameterizedTest
    @EnumSource(value = StompCommand.class, names = {"CONNECT", "SUBSCRIBE", "UNSUBSCRIBE", "DISCONNECT"})
    @DisplayName("メンテナンス中でも、送信以外のフレームは通す")
    void 送信以外は通す(StompCommand command) {
        given(stateHolder.current()).willReturn(state(SystemOperationMode.MAINTENANCE));
        Message<byte[]> message = frame(command);

        assertThat(interceptor.preSend(message, channel)).isSameAs(message);
        verifyNoInteractions(messaging);
    }

    private static MaintenanceModeSnapshot state(SystemOperationMode mode) {
        return new MaintenanceModeSnapshot(mode, null, null);
    }

    private static Message<byte[]> frame(StompCommand command) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(SESSION_ID);
        accessor.setSessionAttributes(Map.of("userId", USER_ID));
        accessor.setDestination("/app/chat.send");
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }
}
