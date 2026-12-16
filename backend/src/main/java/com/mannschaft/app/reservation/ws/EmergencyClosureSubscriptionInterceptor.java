package com.mannschaft.app.reservation.ws;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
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
 * F03.4+ 臨時休業「確認状況」トピックの STOMP 購読認可インターセプタ。
 *
 * <p>STOMP {@code SUBSCRIBE} フレームのうち
 * <b>{@code /topic/teams/{teamId}/emergency-closures/{closureId}/confirmations} 宛先のみ</b>を
 * 認可対象とし、<b>当該チームの ADMIN または DEPUTY_ADMIN であること</b>を
 * {@link AccessControlService#isAdminOrAbove}（認可の正準サービス）へ委譲して検証する。
 * ADMIN / DEPUTY_ADMIN でない者（非メンバー・MEMBER・SUPPORTER・他チーム ADMIN・未認証）の購読は
 * {@link StompRejectedException} をスローして拒否する（ERROR フレーム返却・購読不成立）。</p>
 *
 * <h3>設計上の不変条件</h3>
 * <ul>
 *   <li><b>確認状況トピック以外（chat / lobby / match live / corkboard 等）は素通し</b>する。
 *       宛先パターン判定で本機能のトピックに限定し、既存購読を壊さない。</li>
 *   <li><b>臨時休業の名前空間（{@code /topic/teams/{任意}/emergency-closures} 配下）に入るのに確認状況の厳密形に
 *       一致しない宛先は {@code INVALID_DESTINATION} で拒否</b>する（ワイルドカード購読による迂回を防ぐ多重防御。
 *       一次防御は {@code StompDestinationPolicyInterceptor}・websocket_external_broker_valkey.md §2.7）。</li>
 *   <li>認可の正準は {@link AccessControlService#isAdminOrAbove}（ADMIN + DEPUTY_ADMIN を許可）。
 *       独自 visibility 述語・役割 gate は書かない
 *       （メモリ教訓「可視性は必ず F00 / 正準サービス経由」「独自述語は漏洩源」）。
 *       予約一覧の管理操作（{@code canManage=isAdminOrDeputy}）と権限基準を統一する。</li>
 *   <li>CMP-261124-0159 PR-WS: チームの中身を読む共通の門の親チーム上限（{@link ScopeContentAccessGate#isBeyondTeamContentCap}）を
 *       AND する（非公開チームでは正式メンバー以上。SYSTEM_ADMIN を免除しない）。判定は送出ガード・既存購読の再認可と共有する
 *       {@link EmergencyClosureStompAccess} に置く。</li>
 *   <li>teamId は宛先パターンから抽出し、{@code isAdminOrAbove(userId, teamId, "TEAM")} で
 *       <b>その teamId に対する ADMIN / DEPUTY_ADMIN ロール</b>を判定するため、他チーム管理者による越境（IDOR）も遮断される。</li>
 *   <li>未認証（session userId=null）は ADMIN / DEPUTY_ADMIN ではあり得ないため購読を拒否する
 *       （確認状況一覧は送信者＝チーム管理者専用のため、未ログイン観覧は許容しない）。</li>
 * </ul>
 *
 * <p>登録は {@link com.mannschaft.app.config.WebSocketConfig} の inbound channel に
 * 認証インターセプタ（{@code WebSocketAuthChannelInterceptor}）の<b>後段</b>で行う
 * （CONNECT で確定した session userId を本インターセプタが参照するため・順序が重要）。</p>
 *
 * <p>配信トピック契約（配信側と一字一句一致）:
 * {@code /topic/teams/{teamId}/emergency-closures/{closureId}/confirmations}
 * （{@code teamId} / {@code closureId} はいずれも数値）。</p>
 */
@Component("emergencyClosureSubscriptionInterceptor")
@RequiredArgsConstructor
@Slf4j
public class EmergencyClosureSubscriptionInterceptor implements ChannelInterceptor {

    /** CONNECT 時に {@code WebSocketAuthChannelInterceptor} が格納する session 属性キー。 */
    private static final String SESSION_USER_ID = "userId";


    /**
     * 臨時休業「確認状況」トピックの宛先パターン。
     * {@code /topic/teams/{teamId}/emergency-closures/{closureId}/confirmations} のみにマッチする。
     * teamId / closureId はいずれも数値（{@code \d+}）。それ以外の文字列はマッチさせず素通し（本機能対象外）。
     */
    private static final Pattern CONFIRMATIONS_DESTINATION = Pattern.compile(
            "^/topic/teams/(\\d+)/emergency-closures/(\\d+)/confirmations$");

    /**
     * チーム配下の臨時休業名前空間（{@code /topic/teams/{任意}/emergency-closures} とその配下）。
     * チーム区間が {@code *}・{@code **} 等でも当たるよう、区間の中身は問わない。
     */
    private static final Pattern CLOSURE_NAMESPACE = Pattern.compile("^/topic/teams/.*/emergency-closures(?:/.*)?$");

    private final EmergencyClosureStompAccess emergencyClosureStompAccess;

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

        Matcher matcher = CONFIRMATIONS_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            // 多重防御（websocket_external_broker_valkey.md §2.7）: チーム配下の臨時休業名前空間に入るのに
            // 確認状況の厳密形に一致しない宛先（ワイルドカード・非数値 ID 等）は、購読が成立すると本認可を迂回されるため拒否する。
            if (CLOSURE_NAMESPACE.matcher(destination).matches()) {
                log.debug("臨時休業確認状況の購読を拒否（名前空間内の不正な宛先）");
                throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION, "臨時休業確認状況の購読先が不正です");
            }
            // 確認状況トピック以外（chat / lobby / match live 等）は認可対象外＝素通し（既存topic非破壊）。
            return message;
        }

        long teamId;
        try {
            teamId = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            // 正規表現を通過しているため通常到達しない（数値オーバーフロー時のみ）。安全側に倒して拒否する。
            throw new StompRejectedException(StompErrorCode.INVALID_DESTINATION,
                    "臨時休業の購読先 teamId が不正です: " + destination);
        }

        Long userId = resolveUserId(accessor);

        // 未認証は ADMIN ではあり得ないため拒否（確認状況一覧はチーム管理者専用）。
        if (userId == null) {
            log.debug("臨時休業確認状況の購読を拒否（未認証）: destination={}", destination);
            // 未認証は FORBIDDEN と区別する（x-error-code・設計書 §2.3.2）。文言は従来どおり。
            throw new StompRejectedException(StompErrorCode.UNAUTHENTICATED, "臨時休業確認状況の購読権限がありません");
        }

        // 認可の正準（AccessControlService.isAdminOrAbove）へ委譲。
        // ADMIN + DEPUTY_ADMIN を許可。予約一覧の canManage=isAdminOrDeputy と権限基準を統一する。
        // teamId に対する判定を行うため、他チーム管理者による越境（IDOR）も遮断される。
        if (!emergencyClosureStompAccess.permitsTeam(userId, teamId)) {
            log.debug("臨時休業確認状況の購読を拒否: userId={}, teamId={}, destination={}",
                    userId, teamId, destination);
            // 購読を不成立にする（ERROR フレームが返り SUBSCRIBE は確立しない）。
            throw new StompRejectedException(StompErrorCode.FORBIDDEN, "臨時休業確認状況の購読権限がありません");
        }

        log.debug("臨時休業確認状況の購読を許可: userId={}, teamId={}", userId, teamId);
        return message;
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
