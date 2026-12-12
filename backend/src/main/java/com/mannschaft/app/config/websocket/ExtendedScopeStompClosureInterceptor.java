package com.mannschaft.app.config.websocket;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.NonNull;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

import java.util.List;

/**
 * 先行リリースの範囲外機能の STOMP 閉鎖（陣 A2）。
 *
 * <p>閉鎖キー {@value #CLOSURE_KEY} が無効な間、範囲外機能の STOMP 宛先（{@link #CLOSED_DESTINATIONS}）を閉じる。
 * 向き（{@link Direction}）を持つ2インスタンスを inbound と outbound の各チャンネルに登録する（{@code WebSocketConfig}。
 * Bean は inbound 用、outbound 用は {@link #forOutbound()} で作る）。向きはフレームの中身（購読 ID の有無など）から推測せず、
 * 登録先のチャンネルで決める。チャンネルはコンテキストで1組のため、{@code /ws} と {@code /ws/signage} の両端点のフレームがここを通る。</p>
 * <ul>
 *   <li>inbound の SUBSCRIBE / SEND（宛先が表に当たるもの）: 閉鎖中なら
 *       {@link StompRejectedException}（{@link StompErrorCode#FEATURE_DISABLED}）で拒否する。
 *       {@code StompErrorCodeErrorHandler} が ERROR フレームの {@code x-error-code} に載せ、接続を閉じる。</li>
 *   <li>outbound の配信（broker → client の MESSAGE。購読 ID の有無は問わない）: 閉鎖中なら破棄する（{@code null}。例外は投げない）。
 *       閉鎖キーを ON のまま成立した既存購読へ、OFF へ切り替えた後に届くのを止める。</li>
 *   <li>宛先表に当たらないフレーム、CONNECT / UNSUBSCRIBE / DISCONNECT 等では {@code isEnabled} を呼ばない
 *       （チャット・通知など範囲内の全フレームでキャッシュを叩かない。購読解除・切断も妨げない）。</li>
 * </ul>
 *
 * <h2>登録順（{@code WebSocketConfig}）</h2>
 * <ul>
 *   <li>inbound は<b>宛先ポリシー（{@code StompDestinationPolicyInterceptor}）の直後・各業務の購読認可より前</b>
 *       （「認証 → 宛先ポリシー → 閉鎖 → 各購読認可」）。閉じた機能は誰が叩いても同じ {@code FEATURE_DISABLED}
 *       にし、業務側の {@code FORBIDDEN}／{@code UNAUTHENTICATED} で権限の有無や対象の存在を漏らさない
 *       （HTTP の {@code FeatureGateAspect} がメソッドセキュリティより先に効くのと同じ考え方）。
 *       認証より後にするのは、CONNECT の認証（session userId 確定）を閉鎖と無関係に従来どおり行うため。
 *       宛先ポリシーより後にするのは、宛先の形（正規形・具体的な 1 宛先）を先に確定させ、ワイルドカード等で
 *       宛先表の照合を迂回させないため。</li>
 *   <li>outbound は<b>先頭</b>。閉鎖中の配信を、サイネージ配信の加工など後段の処理より前に捨てる。</li>
 * </ul>
 *
 * <p>宛先表は {@link AntPathMatcher}（区切り {@code /}）のパターン。番人 {@code EarlyReleaseBackgroundClosureGuardTest} (f)
 * が、範囲外パッケージの STOMP 宛先リテラルと {@code @MessageMapping} 宛先がすべてこの表に当たり、範囲内の宛先は当たらず、
 * 表に死んだ行が無いことを検査する。番人は文字列リテラルの宛先を範囲内／範囲外のパッケージで振り分けて読むため、
 * 表のパターンはブローカー接頭辞の定数（{@link #TOPIC}・{@link #APP}）と連結して書く（本クラスは範囲内パッケージに
 * あり、パターンそのものを宛先リテラルとして書くと「範囲内の宛先が閉じられている」と誤検出されるため）。</p>
 */
@Slf4j
@Component
public class ExtendedScopeStompClosureInterceptor implements ChannelInterceptor {

    /** 範囲外機能をまとめて閉じる閉鎖キー（陣 A1 と同じ。名前の正本は {@link ExtendedScopeGate#CLOSURE_KEY}）。 */
    static final String CLOSURE_KEY = ExtendedScopeGate.CLOSURE_KEY;

    /** ブローカー宛先の接頭辞（{@code WebSocketConfig#configureMessageBroker}）。 */
    private static final String TOPIC = "/topic";

    /** アプリケーション宛先の接頭辞（{@code WebSocketConfig#configureMessageBroker}）。 */
    private static final String APP = "/app";

    /** 閉鎖する STOMP 宛先（Ant パターン）。 */
    public static final List<String> CLOSED_DESTINATIONS = List.of(
            // コルクボード（購読認可なし＝既存の穴。閉鎖中は匿名を含め誰も購読できない）
            TOPIC + "/corkboard/**",
            // 試合ライブ観戦
            TOPIC + "/matches/**",
            // 臨時休業の確認状況（範囲内の /topic/teams/** は閉じないよう、確認状況の宛先だけに絞る）
            TOPIC + "/teams/*/emergency-closures/*/confirmations",
            // デジタルサイネージ（/ws/signage 端点の配信もこの宛先）
            TOPIC + "/signage/**",
            // 村（ロビー在席の配信）
            TOPIC + "/villages/**",
            // 村ロビー在席の join / heartbeat / leave
            APP + "/villages/**");

    private static final AntPathMatcher MATCHER = new AntPathMatcher("/");

    /** 登録先チャンネルの向き。 */
    public enum Direction {
        /** clientInboundChannel（client → server の SUBSCRIBE / SEND）。拒否は例外で返す。 */
        INBOUND,
        /** clientOutboundChannel（broker → client の配信）。閉鎖中は黙って破棄する。 */
        OUTBOUND
    }

    private final FeatureFlagService featureFlagService;
    private final Direction direction;

    /** inbound 用（Spring が注入する Bean）。 */
    @Autowired
    public ExtendedScopeStompClosureInterceptor(FeatureFlagService featureFlagService) {
        this(featureFlagService, Direction.INBOUND);
    }

    private ExtendedScopeStompClosureInterceptor(FeatureFlagService featureFlagService, Direction direction) {
        this.featureFlagService = featureFlagService;
        this.direction = direction;
    }

    /** 同じ閉鎖キーの判定を使う outbound 用インスタンスを作る。 */
    public ExtendedScopeStompClosureInterceptor forOutbound() {
        return new ExtendedScopeStompClosureInterceptor(featureFlagService, Direction.OUTBOUND);
    }

    public Direction direction() {
        return direction;
    }

    @Override
    public Message<?> preSend(@NonNull Message<?> message, @NonNull MessageChannel channel) {
        MessageHeaders headers = message.getHeaders();
        SimpMessageType type = SimpMessageHeaderAccessor.getMessageType(headers);
        if (type != SimpMessageType.SUBSCRIBE && type != SimpMessageType.MESSAGE) {
            // CONNECT・UNSUBSCRIBE・DISCONNECT・HEARTBEAT 等は宛先の閉鎖と無関係（購読解除・切断を妨げない）
            return message;
        }
        String destination = SimpMessageHeaderAccessor.getDestination(headers);
        if (destination == null || !isClosedDestination(destination)) {
            return message;
        }
        if (featureFlagService.isEnabled(CLOSURE_KEY)) {
            return message;
        }
        if (direction == Direction.OUTBOUND) {
            // broker → client の配信。閉鎖中は既存購読へも届けない（購読 ID の有無に依らず、例外も投げない）
            log.debug("範囲外機能の閉鎖により配信を破棄: destination={}", destination);
            return null;
        }
        // inbound の SUBSCRIBE / SEND（client → server）
        throw new StompRejectedException(StompErrorCode.FEATURE_DISABLED,
                "この機能は現在提供していません");
    }

    /** 宛先が閉鎖宛先表のいずれかに当たるか。 */
    static boolean isClosedDestination(String destination) {
        for (String pattern : CLOSED_DESTINATIONS) {
            if (MATCHER.match(pattern, destination)) {
                return true;
            }
        }
        return false;
    }
}
