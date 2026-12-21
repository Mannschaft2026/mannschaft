package com.mannschaft.app.signage.websocket;

import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

/**
 * CONNECTの端末capabilityを確定し、掲示SUBSCRIBE/SEND境界を強制する。共通JWTには触れない。
 *
 * <p>端末tokenは STOMP 標準の {@code passcode} header で受け取る（CMP-261124-0159）。Spring は {@code passcode} だけを
 * フレームのデコード時点で資格情報として退避し（{@code StompHeaderAccessor#protectPasscode}）、native header を
 * {@code PROTECTED} に置き換える。独自 header だと {@code StompDecoder} の TRACE ログ（本インターセプタより前）に
 * 平文が出るため、資格を他の header で受け取ってはならない。検証後は退避先の資格 header も除去し、
 * 後段（broker の DEBUG ログ等）へ持ち込まない。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SignageSubscriptionInterceptor implements ChannelInterceptor {
    /** 端末tokenを載せる CONNECT header。デコード時に Spring が平文を退避・伏字化する STOMP 標準の passcode。 */
    static final String TOKEN_HEADER = StompHeaderAccessor.STOMP_PASSCODE_HEADER;
    /** {@code StompHeaderAccessor} が passcode の平文を退避する内部 header 名（Spring 側は非公開定数）。 */
    static final String CREDENTIALS_HEADER = "stompCredentials";
    private final SignageSocketSessions sessions;
    private final SignageSocketAccessReader reader;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) return message;
        StompCommand command = accessor.getCommand();
        String sessionId = accessor.getSessionId();
        if (command == StompCommand.CONNECT || command == StompCommand.STOMP) {
            return connect(message, accessor);
        }
        if (command == StompCommand.DISCONNECT) sessions.close(sessionId, accessor.getSessionAttributes());
        if (command == StompCommand.UNSUBSCRIBE) sessions.unsubscribe(sessionId, accessor.getSubscriptionId());
        String destination = accessor.getDestination();
        // 配信型（SEND に限らず、クライアントが偽造した MESSAGE 等も含む）で判定する。一次防御は前段の
        // StompDestinationPolicyInterceptor（サーバ専用コマンドと /app/ 以外への配信型を拒否）で、ここは多重防御。
        if (accessor.getMessageType() == SimpMessageType.MESSAGE && SignageSocketDestination.inNamespace(destination)) {
            throw reject(StompErrorCode.FORBIDDEN);
        }
        if (command != StompCommand.SUBSCRIBE) return message;
        // 同IDの差替えで、過去のexact購読資格をwildcard等へ引き継がせない。
        sessions.unsubscribe(sessionId, accessor.getSubscriptionId());
        if (!SignageSocketDestination.inNamespace(destination)) return message;
        Long screenId = SignageSocketDestination.screenId(destination)
                .orElseThrow(() -> reject(StompErrorCode.INVALID_DESTINATION));
        var access = sessions.session(sessionId).orElseThrow(() -> reject(StompErrorCode.UNAUTHENTICATED));
        if (!screenId.equals(access.screenId()) || accessor.getSubscriptionId() == null
                || accessor.getSubscriptionId().isBlank()) throw reject(StompErrorCode.FORBIDDEN);
        try {
            if (!reader.permits(access.tokenId(), screenId, access.peerIp())) throw reject(StompErrorCode.FORBIDDEN);
        } catch (StompRejectedException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            log.warn("掲示WSの購読照合を拒否: {}", failure.getClass().getSimpleName());
            throw reject(StompErrorCode.FORBIDDEN);
        }
        sessions.bind(sessionId, accessor.getSubscriptionId(), destination);
        return message;
    }

    private Message<?> connect(Message<?> message, StompHeaderAccessor original) {
        boolean presented = original.getNativeHeader(TOKEN_HEADER) != null;
        String passcode = original.getPasscode();
        var accessor = original.isMutable() ? original : StompHeaderAccessor.wrap(message);
        accessor.removeNativeHeader(TOKEN_HEADER);
        accessor.removeHeader(CREDENTIALS_HEADER);
        Message<?> sanitized = original.isMutable() ? message
                : MessageBuilder.createMessage(message.getPayload(), accessor.getMessageHeaders());
        sessions.clear(accessor.getSessionId());
        if (!presented && passcode == null) return sanitized;
        // 伏字化されずに届いた値（"PROTECTED" の直送等）や空値は、資格の提示失敗として拒否する。
        if (passcode == null || passcode.isBlank()) {
            throw reject(StompErrorCode.UNAUTHENTICATED);
        }
        var attributes = accessor.getSessionAttributes();
        Object peer = attributes == null ? null : attributes.get(SignagePeerHandshakeInterceptor.PEER_IP_ATTRIBUTE);
        if (!(peer instanceof String peerIp) || accessor.getSessionId() == null) throw reject(StompErrorCode.UNAUTHENTICATED);
        try {
            var projection = reader.authenticate(passcode, peerIp)
                    .orElseThrow(() -> reject(StompErrorCode.UNAUTHENTICATED));
            if (!sessions.establish(accessor.getSessionId(), attributes, projection, peerIp)) {
                throw reject(StompErrorCode.UNAUTHENTICATED);
            }
        } catch (StompRejectedException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            // DB例外のmessage/causeに入力値が含まれても、ログやSTOMP ERRORへ転記しない。
            log.warn("掲示WSのCONNECT照合を拒否: {}", failure.getClass().getSimpleName());
            throw reject(StompErrorCode.UNAUTHENTICATED);
        }
        return sanitized;
    }

    private static StompRejectedException reject(StompErrorCode code) {
        return new StompRejectedException(code, "掲示WebSocketの資格または宛先が許可されていません");
    }
}
