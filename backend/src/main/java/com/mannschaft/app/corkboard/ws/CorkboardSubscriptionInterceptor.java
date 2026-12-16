package com.mannschaft.app.corkboard.ws;

import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * コルクボード {@code /topic/corkboard/{boardId}} の STOMP 購読認可インターセプタ（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>これまでコルクボードには購読認可が無く、認証済みなら任意の boardId を購読してカード本体を受信できた。
 * REST の閲覧と同じ門（{@link CorkboardStompAccess}）で SUBSCRIBE を認可する。</p>
 *
 * <ul>
 *   <li>宛先は末尾厳密一致（{@code ^/topic/corkboard/(\\d+)$}）。コルクボード名前空間に入るのに一致しない宛先は
 *       {@code INVALID_DESTINATION}（ワイルドカード購読による迂回を防ぐ多重防御。一次防御は {@code StompDestinationPolicyInterceptor}）。</li>
 *   <li>未認証は {@code UNAUTHENTICATED}、受信できない（不在・削除済みを含む）は {@code FORBIDDEN}（不在と非該当を区別しない）。</li>
 *   <li>コルクボード以外の宛先は素通し。</li>
 * </ul>
 *
 * <p>登録は {@link com.mannschaft.app.config.WebSocketConfig} の inbound channel に、認証インターセプタの後段で行う。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CorkboardSubscriptionInterceptor implements ChannelInterceptor {

    /** CONNECT 時に {@code WebSocketAuthChannelInterceptor} が格納する session 属性キー。 */
    private static final String SESSION_USER_ID = "userId";

    private final CorkboardStompAccess corkboardStompAccess;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
        if (!StompCommand.SUBSCRIBE.equals(accessor.getCommand())) {
            return message;
        }
        String destination = accessor.getDestination();
        if (destination == null) {
            return message;
        }
        if (!corkboardStompAccess.handles(destination)) {
            if (CorkboardStompAccess.inNamespace(destination)) {
                log.debug("コルクボード購読を拒否（名前空間内の不正な宛先）");
                throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "コルクボードの購読先が不正です");
            }
            return message;
        }
        Long userId = resolveUserId(accessor);
        if (userId == null) {
            throw new StompRejectedException(StompErrorCode.UNAUTHENTICATED, "コルクボードの購読権限がありません");
        }
        if (!corkboardStompAccess.permits(userId, destination)) {
            log.debug("コルクボード購読を拒否: userId={}, destination={}", userId, destination);
            throw new StompRejectedException(StompErrorCode.FORBIDDEN, "コルクボードの購読権限がありません");
        }
        return message;
    }

    private Long resolveUserId(StompHeaderAccessor accessor) {
        Map<String, Object> sessionAttributes = accessor.getSessionAttributes();
        if (sessionAttributes == null) {
            return null;
        }
        Object value = sessionAttributes.get(SESSION_USER_ID);
        return (value instanceof Long longValue) ? longValue : null;
    }
}
