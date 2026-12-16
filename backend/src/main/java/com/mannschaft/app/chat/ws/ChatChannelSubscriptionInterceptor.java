package com.mannschaft.app.chat.ws;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AC-11【セキュリティ・IDOR 根治】チャットチャネルの STOMP 購読認可インターセプタ。
 *
 * <p>設計書 {@code docs/architecture/websocket_external_broker_valkey.md} §2.6 / AC-11。
 * STOMP {@code SUBSCRIBE} フレームのうち {@code /topic/channels/{channelId}}（本文）と
 * {@code /topic/channels/{channelId}/events}（削除・アーカイブ・kick のイベント）を認可対象とし、
 * <b>REST の閲覧認可と同一の述語でチャネルの閲覧可否を検査</b>して、閲覧できない利用者の購読を
 * {@link StompRejectedException} をスローして拒否する（ERROR フレーム返却・購読不成立）。
 * 判定は入力中通知の所属検査と共有する {@link ChatChannelStompAccess} に置く。</p>
 *
 * <h3>設計上の不変条件</h3>
 * <ul>
 *   <li><b>宛先は末尾厳密一致（{@code ^/topic/channels/(\d+)(/events)?$}）</b>。本文と events は同じメンバーシップで
 *       認可する（events は非公開チャネル・DM の存在、削除・アーカイブ時刻、kick された userId を運ぶため）。</li>
 *   <li><b>認可は SUBSCRIBE 時だけ</b>。kick された本人は、kick 前に成立した events の購読で {@code MEMBER_KICKED} を
 *       受け取れる（FE がチャネルを閉じる合図になる）。kick・退出・除名・非公開化の後に成立済みの購読へ本文を届けないのは
 *       送出ガード {@code TeamContentOutboundGuardInterceptor} と既存購読の再認可（CMP-261124-0159 PR-WS・F00 §20.5.5）。</li>
 *   <li><b>チャネル以外の宛先（match live / emergency-closure / corkboard / signage 等）は素通し</b>する
 *       （パターン不一致＝認可対象外）。</li>
 *   <li><b>チャネル名前空間（{@code /topic/channels} 配下）に入るのに本体・events のどちらにも一致しない宛先は
 *       {@code INVALID_DESTINATION} で拒否</b>する（ワイルドカード購読による本認可の迂回を防ぐ多重防御・§2.7。
 *       一次防御は {@code StompDestinationPolicyInterceptor}）。</li>
 *   <li><b>未認証（session userId=null）は {@code UNAUTHENTICATED} で拒否</b>する。</li>
 *   <li><b>チャネル不在／論理削除済みは {@code FORBIDDEN} で拒否</b>する（存在を漏らさず安全側に倒す）。</li>
 *   <li><b>全種別を REST と同じ述語で認可</b>する（{@code ChatChannelAccessGuard#canViewChannel}）。メンバーシップ制の種別は
 *       {@code chat_channel_members} 行、{@code TOURNAMENT_CHAT}／{@code TOURNAMENT_DIVISION_CHAT} は大会連絡スペースの閲覧権、
 *       {@code EVENT_CHAT} はイベントスコープのメンバー、{@code VILLAGE_LOBBY} は村の現役メンバーを要求する。</li>
 * </ul>
 *
 * <p>登録は {@link com.mannschaft.app.config.WebSocketConfig} の inbound channel に
 * 認証インターセプタ（{@code WebSocketAuthChannelInterceptor}）の<b>後段</b>で行う
 * （CONNECT で確定した session userId を本インターセプタが参照するため・順序が重要）。</p>
 *
 * <p>配信トピック契約（配信側 {@code ChatMessagePublisher}・{@code ChatTypingController}・{@code ChatChannelEventPublisher} と一致）:
 * {@code /topic/channels/{channelId}}・{@code /topic/channels/{channelId}/events}（{@code channelId} は数値）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ChatChannelSubscriptionInterceptor implements ChannelInterceptor {

    /** CONNECT 時に {@code WebSocketAuthChannelInterceptor} が格納する session 属性キー。 */
    private static final String SESSION_USER_ID = "userId";

    /** チャネルの本文・イベントの宛先（末尾厳密一致。channelId は数値）。 */
    private static final Pattern CHANNEL_DESTINATION = Pattern.compile("^/topic/channels/(\\d+)(/events)?$");

    /** チャネル名前空間のプレフィックス。 */
    private static final String CHANNEL_NAMESPACE = "/topic/channels";

    private final ChatChannelStompAccess chatChannelStompAccess;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);

        // SUBSCRIBE 以外（CONNECT / SEND / UNSUBSCRIBE / DISCONNECT 等）は素通し。
        if (!StompCommand.SUBSCRIBE.equals(accessor.getCommand())) {
            return message;
        }

        String destination = accessor.getDestination();
        if (destination == null) {
            return message;
        }

        Matcher matcher = CHANNEL_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            // 多重防御（§2.7）: チャネル名前空間に入るのに既知の形（本体・events）に一致しない宛先
            // （ワイルドカード・非正規形等）は、後段で購読が成立すると本認可を迂回されるため拒否する。
            if (inChannelNamespace(destination)) {
                log.debug("チャネル購読を拒否（名前空間内の不正な宛先）");
                throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "チャネルの購読先が不正です");
            }
            // チャットチャネル以外（match live / emergency-closure / corkboard / signage 等）は素通し。
            return message;
        }

        long channelId;
        try {
            channelId = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            // 正規表現を通過しているため通常到達しない（数値オーバーフロー時のみ）。安全側に倒して拒否する。
            throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION,
                    "チャネルの購読先 ID が不正です: " + destination);
        }

        Long userId = resolveUserId(accessor);
        switch (chatChannelStompAccess.decide(channelId, userId)) {
            case ALLOWED -> {
                log.debug("チャネル購読を許可: userId={}, channelId={}, destination={}", userId, channelId, destination);
                return message;
            }
            case UNAUTHENTICATED -> {
                log.debug("チャネル購読を拒否（未認証）: destination={}", destination);
                // 未認証は FORBIDDEN と区別する（x-error-code・設計書 §2.3.2）。文言は従来どおり。
                throw new StompRejectedException(StompErrorCode.UNAUTHENTICATED, "チャネルの購読権限がありません");
            }
            case DENIED -> {
                log.debug("チャネル購読を拒否（閲覧権なし／不在）: userId={}, channelId={}, destination={}",
                        userId, channelId, destination);
                // 購読を不成立にする（ERROR フレームが返り SUBSCRIBE は確立しない）。
                throw new StompRejectedException(StompErrorCode.FORBIDDEN, "チャネルの購読権限がありません");
            }
            case CLOSED -> {
                log.debug("チャネル購読を拒否（範囲外チャンネルの閉鎖）: userId={}, channelId={}", userId, channelId);
                // 他の閉じた宛先（ExtendedScopeStompClosureInterceptor）と同じ FEATURE_DISABLED（x-error-code）
                throw new StompRejectedException(StompErrorCode.FEATURE_DISABLED, "この機能は現在提供していません");
            }
            default -> throw new IllegalStateException("未知の判定");
        }
    }

    /** 宛先がチャネル名前空間（{@code /topic/channels} またはその配下）に入るか。 */
    private static boolean inChannelNamespace(String destination) {
        return destination.equals(CHANNEL_NAMESPACE) || destination.startsWith(CHANNEL_NAMESPACE + "/");
    }

    /**
     * CONNECT 時に {@link com.mannschaft.app.config.WebSocketAuthChannelInterceptor} が
     * session 属性へ格納した userId を取り出す。未認証（属性なし）は {@code null} を返す。
     */
    private Long resolveUserId(StompHeaderAccessor accessor) {
        Map<String, Object> sessionAttributes = accessor.getSessionAttributes();
        if (sessionAttributes == null) {
            return null;
        }
        Object value = sessionAttributes.get(SESSION_USER_ID);
        return (value instanceof Long longValue) ? longValue : null;
    }
}
