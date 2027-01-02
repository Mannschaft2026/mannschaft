package com.mannschaft.app.common.websocket;

import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * STOMP のクライアント入力（SEND・SUBSCRIBE）の宛先を、ブローカーへ届く前に既定拒否で絞り込むインターセプタ。
 *
 * <p>設計書 {@code docs/architecture/websocket_external_broker_valkey.md} §2.7。
 * SimpleBroker は、クライアントから来た {@code /topic}・{@code /queue}・{@code /user} 宛ての SEND を
 * そのまま購読者へ配り、{@code *}・{@code **}・{@code ?} を含む購読を AntPathMatcher のパターンとして受け付ける。
 * 個別の購読認可インターセプタは自分の宛先に厳密一致したときだけ働くため、
 * これだけでは偽メッセージの注入（なりすまし）とワイルドカード購読による盗聴を止められない。
 * 本インターセプタは宛先の形そのものを許可リストで縛り、個別の認可が働く前提（宛先が具体的な 1 つであること）を保証する。</p>
 *
 * <h3>規則</h3>
 * <ul>
 *   <li><b>サーバ専用コマンド</b>（{@code MESSAGE}・{@code CONNECTED}・{@code RECEIPT}・{@code ERROR}）: クライアントが送ってきたら
 *       宛先を問わず {@link StompErrorCode#FORBIDDEN} で拒否する。{@code StompDecoder} はこれらを拒まず、
 *       とくに {@code MESSAGE} は {@link SimpMessageType#MESSAGE} のまま SimpleBroker・{@code UserDestinationMessageHandler}
 *       が購読者へ配るため、SEND だけを見る検査を迂回した偽メッセージ注入になる。</li>
 *   <li><b>配信型（{@link SimpMessageType#MESSAGE}）</b>: 判定はコマンドでなくメッセージ型で行い、
 *       「コマンドが SEND かつ宛先が {@code /app/} 始まり（アプリのメッセージハンドラ宛て）」だけを通す。
 *       {@code /topic}・{@code /queue}・{@code /user} などそれ以外は形を問わず {@link StompErrorCode#FORBIDDEN}、
 *       宛先なし・正規形でない {@code /app/} 宛ては {@link StompErrorCode#INVALID_DESTINATION} で拒否する。</li>
 *   <li><b>SUBSCRIBE</b>: 宛先は正規形（{@code /} 始まり、{@code //}・{@code .}・{@code ..} の区間・末尾 {@code /}・
 *       {@code * ? { }}・空白や制御文字を含まない）で、かつ {@link #SUBSCRIBABLE_DESTINATIONS} のいずれかに
 *       一致しなければ {@link StompErrorCode#INVALID_DESTINATION} で拒否する。
 *       {@code /queue/...} の直接購読は許さず、ユーザー宛ては {@code /user/queue/...} 経由に限る。</li>
 *   <li>その他（CONNECT・UNSUBSCRIBE・DISCONNECT・ハートビート等）は対象外。</li>
 * </ul>
 *
 * <p>後段の掲示インターセプタ（{@code SignageSubscriptionInterceptor}）も掲示名前空間への配信型を拒否するが、
 * 本インターセプタが先に効くため、クライアント由来の配信型が {@code /app/} 以外へ届くことはない。</p>
 *
 * <p>本インターセプタは「宛先の形」だけを見る。誰がその宛先を購読してよいかは、後段の各購読認可インターセプタ
 * （チャット・match ライブ・臨時休業確認状況・掲示）が決める。</p>
 *
 * <h3>登録順（{@code WebSocketConfig}）</h3>
 * <p>認証（{@code WebSocketAuthChannelInterceptor}）の直後、各購読認可より前に置く。
 * 拡張スコープの閉鎖インターセプタ（{@code ExtendedScopeStompClosureInterceptor}）は本ポリシーの直後に置き、
 * 「認証 → 本ポリシー → 閉鎖 → 各購読認可」の順とする。</p>
 *
 * <p>許可リストと実在する配信先・FE の購読先の一致は番人 {@code StompDestinationPolicyGuardTest} が検査する。
 * 配信先を足すときは本表と番人の表を同時に更新すること。</p>
 */
@Component
@Slf4j
public class StompDestinationPolicyInterceptor implements ChannelInterceptor {

    /** アプリのメッセージハンドラ宛てプレフィックス（{@code WebSocketConfig#setApplicationDestinationPrefixes}）。 */
    static final String APPLICATION_PREFIX = "/app/";

    /** ブローカー宛先の接頭辞（{@code WebSocketConfig#configureMessageBroker}）。 */
    private static final String TOPIC = "/topic";

    /** ユーザー宛先の接頭辞（{@code WebSocketConfig#configureMessageBroker}）。 */
    private static final String USER = "/user";

    /** テンプレート中の数値 ID の差し込み。 */
    static final String ID_PLACEHOLDER = "{id}";

    /** テンプレート中の UUID の差し込み。 */
    static final String UUID_PLACEHOLDER = "{uuid}";

    /** 数値 ID の区間。 */
    private static final String ID_SEGMENT = "[0-9]+";

    /** UUID の区間。 */
    private static final String UUID_SEGMENT =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    /**
     * クライアントが送ってはならないサーバ専用コマンド（STOMP 1.2 で server frame と定めるもの）。
     */
    private static final Set<StompCommand> SERVER_ONLY_COMMANDS =
            EnumSet.of(StompCommand.MESSAGE, StompCommand.CONNECTED, StompCommand.RECEIPT, StompCommand.ERROR);

    /**
     * クライアントが購読してよい宛先の許可リスト（サーバが実際に配信する宛先と 1 対 1）。
     * 死んだ行（配信元の無い行）を置かない。
     *
     * <p>テンプレートは接頭辞の定数（{@link #TOPIC}・{@link #USER}）と連結して書く。宛先そのものを文字列リテラルで
     * 書くと、STOMP 宛先リテラルを読む番人（拡張スコープの閉鎖宛先表の検査など）が「範囲内のパッケージが
     * 閉鎖対象の宛先を使っている」と誤読するため。</p>
     */
    static final List<SubscribableDestination> SUBSCRIBABLE_DESTINATIONS = List.of(
            new SubscribableDestination(TOPIC + "/channels/" + ID_PLACEHOLDER),
            new SubscribableDestination(TOPIC + "/channels/" + ID_PLACEHOLDER + "/events"),
            new SubscribableDestination(TOPIC + "/corkboard/" + ID_PLACEHOLDER),
            new SubscribableDestination(TOPIC + "/matches/" + UUID_PLACEHOLDER + "/live"),
            new SubscribableDestination(TOPIC + "/teams/" + ID_PLACEHOLDER + "/emergency-closures/" + ID_PLACEHOLDER
                    + "/confirmations"),
            new SubscribableDestination(TOPIC + "/villages/" + UUID_PLACEHOLDER + "/lobby/presence"),
            new SubscribableDestination(TOPIC + "/signage/" + ID_PLACEHOLDER + "/emergency"),
            new SubscribableDestination(TOPIC + "/signage/" + ID_PLACEHOLDER + "/update"),
            new SubscribableDestination(USER + "/queue/notifications"),
            new SubscribableDestination(USER + "/queue/errors"),
            new SubscribableDestination(USER + "/queue/chat-unread"));

    /** ワイルドカード（AntPathMatcher の {@code * ? {}}）と空白・制御文字。 */
    private static final Pattern FORBIDDEN_CHARACTERS = Pattern.compile("[*?{}\\s\\p{Cntrl}]");

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
        StompCommand command = accessor.getCommand();
        if (command != null && SERVER_ONLY_COMMANDS.contains(command)) {
            // サーバ専用コマンドの偽造。MESSAGE はブローカーがそのまま購読者へ配るため、宛先を問わず拒否する。
            log.debug("STOMP {} を拒否（クライアントからのサーバ専用コマンド）", command);
            throw new StompRejectedException(StompErrorCode.FORBIDDEN, "このコマンドは送信できません");
        }
        SimpMessageType type = accessor.getMessageType();
        if (type == SimpMessageType.MESSAGE) {
            // コマンドでなくメッセージ型で判定する（ブローカーが配るか否かはメッセージ型で決まるため）。
            if (!StompCommand.SEND.equals(command)) {
                log.debug("STOMP 配信型を拒否（SEND 以外のコマンド: {}）", command);
                throw new StompRejectedException(StompErrorCode.FORBIDDEN, "この宛先へは送信できません");
            }
            checkSend(accessor.getDestination());
        } else if (type == SimpMessageType.SUBSCRIBE) {
            checkSubscribe(accessor.getDestination());
        }
        return message;
    }

    private static void checkSend(String destination) {
        if (destination == null) {
            log.debug("STOMP SEND を拒否（宛先なし）");
            throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "送信先が不正です");
        }
        if (!destination.startsWith(APPLICATION_PREFIX)) {
            // ブローカー宛ての直送は、購読者への偽メッセージ注入（なりすまし）になるため形を問わず一律拒否する。
            log.debug("STOMP SEND を拒否（ブローカー宛ての直送）");
            throw new StompRejectedException(StompErrorCode.FORBIDDEN, "この宛先へは送信できません");
        }
        if (!isCanonical(destination)) {
            log.debug("STOMP SEND を拒否（宛先が正規形でない）");
            throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "送信先が不正です");
        }
    }

    private static void checkSubscribe(String destination) {
        if (!isCanonical(destination) || !isSubscribable(destination)) {
            // ワイルドカード・非正規形・未知の宛先は、個別の購読認可を迂回させないため一律拒否する。
            log.debug("STOMP SUBSCRIBE を拒否（許可リスト外の宛先）");
            throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "購読先が不正です");
        }
    }

    /** 許可リストのいずれかに一致するか。 */
    static boolean isSubscribable(String destination) {
        return SUBSCRIBABLE_DESTINATIONS.stream().anyMatch(d -> d.pattern().matcher(destination).matches());
    }

    /**
     * 宛先が正規形か。{@code /} 始まりで、空の区間（{@code //}・末尾 {@code /}）、{@code .}・{@code ..} の区間、
     * ワイルドカード文字、空白・制御文字を含まないこと。
     */
    static boolean isCanonical(String destination) {
        if (destination == null || destination.length() < 2 || destination.charAt(0) != '/') {
            return false;
        }
        if (FORBIDDEN_CHARACTERS.matcher(destination).find()) {
            return false;
        }
        for (String segment : destination.substring(1).split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 購読可能な宛先 1 種。
     *
     * @param template 人間向けの表記（{@value #ID_PLACEHOLDER} は数値、{@value #UUID_PLACEHOLDER} は UUID）
     * @param pattern  宛先全体に一致させる正規表現（テンプレートから作る）
     */
    record SubscribableDestination(String template, Pattern pattern) {
        SubscribableDestination(String template) {
            this(template, toPattern(template));
        }

        private static Pattern toPattern(String template) {
            StringBuilder regex = new StringBuilder("^");
            int i = 0;
            while (i < template.length()) {
                if (template.startsWith(ID_PLACEHOLDER, i)) {
                    regex.append(ID_SEGMENT);
                    i += ID_PLACEHOLDER.length();
                } else if (template.startsWith(UUID_PLACEHOLDER, i)) {
                    regex.append(UUID_SEGMENT);
                    i += UUID_PLACEHOLDER.length();
                } else {
                    int next = nextPlaceholder(template, i);
                    regex.append(Pattern.quote(template.substring(i, next)));
                    i = next;
                }
            }
            return Pattern.compile(regex.append('$').toString());
        }

        private static int nextPlaceholder(String template, int from) {
            int id = template.indexOf(ID_PLACEHOLDER, from);
            int uuid = template.indexOf(UUID_PLACEHOLDER, from);
            int next = template.length();
            if (id >= 0) {
                next = Math.min(next, id);
            }
            if (uuid >= 0) {
                next = Math.min(next, uuid);
            }
            return next;
        }
    }
}
