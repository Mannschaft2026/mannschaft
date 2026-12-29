package com.mannschaft.app.admin.websocket;

import com.mannschaft.app.admin.AdminErrorCode;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.i18n.ErrorMessageResolver;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.websocket.relay.WebSocketRelayConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * メンテナンス中（閲覧のみ・全面停止とも）、接続済みの利用者からの SEND を業務の処理へ渡さないインターセプタ（F10.1）。
 *
 * <p>送信者へはエラーを届けるが、再接続の連発を避けるため接続は切らない。例外を投げると
 * STOMP の ERROR フレームになり接続が閉じるので、投げずに {@code null} を返して止める。</p>
 *
 * <p>エラーは {@code /user/queue/errors} の購読のうち、送信したセッションだけに届ける（同じ利用者の別タブへは
 * 出さない）。宛先の利用者名にセッション ID を使うと、Spring はそのセッションだけに解決する。
 * 匿名の接続でも届く。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaintenanceStompSendInterceptor implements ChannelInterceptor {

    private static final String ERROR_DESTINATION = "/queue/errors";

    /** 接続時に {@code WebSocketAuthChannelInterceptor} が置く利用者 ID。匿名の接続には無い。 */
    private static final String SESSION_USER_ID = "userId";

    private final ObjectProvider<MaintenanceModeStateHolder> stateHolderProvider;
    /** 配信部品はこのインターセプタを登録する WebSocket 構成が作るため、循環を避けて遅延解決する。 */
    private final ObjectProvider<SimpMessagingTemplate> messagingTemplateProvider;
    private final ObjectProvider<UserLocaleCache> userLocaleCacheProvider;
    private final MessageSource messageSource;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        // 前段の宛先ポリシーを通った配信型は、アプリのメッセージハンドラ宛ての SEND だけ。
        if (SimpMessageHeaderAccessor.getMessageType(message.getHeaders()) != SimpMessageType.MESSAGE) {
            return message;
        }
        MaintenanceModeStateHolder stateHolder = stateHolderProvider.getIfAvailable();
        if (stateHolder == null) {
            return message;
        }
        SystemOperationMode mode = stateHolder.current().mode();
        if (mode == SystemOperationMode.NORMAL) {
            return message;
        }
        notifySender(message.getHeaders(), AdminErrorCode.unavailableIn(mode));
        return null;
    }

    private void notifySender(MessageHeaders received, AdminErrorCode code) {
        String sessionId = SimpMessageHeaderAccessor.getSessionId(received);
        SimpMessagingTemplate messagingTemplate = messagingTemplateProvider.getIfAvailable();
        if (sessionId == null || messagingTemplate == null) {
            log.warn("メンテナンス中の送信を止めたが、送信者へ知らせられない（セッション ID か配信部品が無い）");
            return;
        }
        SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        headers.setSessionId(sessionId);
        // 送信元のセッションはこのノードにしか無いので、他ノードへ中継しない。
        headers.setHeader(WebSocketRelayConstants.RELAY_MARKER_HEADER, Boolean.TRUE);
        headers.setLeaveMutable(true);
        try {
            String text = new ErrorMessageResolver(messageSource).resolve(code, localeOf(received));
            messagingTemplate.convertAndSendToUser(sessionId, ERROR_DESTINATION,
                    new ErrorResponse(new ErrorResponse.ErrorDetail(code.getCode(), text, List.of())),
                    headers.getMessageHeaders());
        } catch (RuntimeException e) {
            // ここで投げると接続が切れる。送信は止まっているので、知らせられなかったことだけを残す。
            log.warn("メンテナンス中の送信を止めたが、送信者へ知らせられない: sessionId={}", sessionId, e);
        }
    }

    /** 利用者の言語。DB が読めないときも、コードと ja の文言は届ける。 */
    private Locale localeOf(MessageHeaders received) {
        Map<String, Object> session = SimpMessageHeaderAccessor.getSessionAttributes(received);
        UserLocaleCache locales = userLocaleCacheProvider.getIfAvailable();
        if (locales == null || session == null || !(session.get(SESSION_USER_ID) instanceof Long userId)) {
            return Locale.JAPANESE;
        }
        try {
            return Locale.forLanguageTag(locales.getLocale(userId));
        } catch (RuntimeException e) {
            log.warn("利用者の言語を読めないため ja で知らせる: userId={}", userId, e);
            return Locale.JAPANESE;
        }
    }
}
