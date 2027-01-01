package com.mannschaft.app.config;

import com.mannschaft.app.admin.websocket.MaintenanceStompSendInterceptor;
import com.mannschaft.app.chat.ws.ChatChannelSubscriptionInterceptor;
import com.mannschaft.app.common.websocket.StompDestinationPolicyInterceptor;
import com.mannschaft.app.common.websocket.StompErrorCodeErrorHandler;
import com.mannschaft.app.config.websocket.ExtendedScopeStompClosureInterceptor;
import com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor;
import com.mannschaft.app.match.live.MatchLiveSubscriptionInterceptor;
import com.mannschaft.app.reservation.ws.EmergencyClosureSubscriptionInterceptor;
import com.mannschaft.app.signage.websocket.SignageDeliveryInterceptor;
import com.mannschaft.app.signage.websocket.SignageSubscriptionInterceptor;
import com.mannschaft.app.signage.websocket.SignagePeerHandshakeInterceptor;
import com.mannschaft.app.websocket.access.StompSubscriptionLedger;
import com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * WebSocket (STOMP) 設定。リアルタイム通知・チャットメッセージ配信に使用する。
 *
 * <p>ブローカーは全環境で各ノード内の SimpleBroker。マルチノード配信は
 * {@code com.mannschaft.app.websocket.relay} の <b>Valkey Pub/Sub 中継（relay）</b>が担う
 * （feature flag {@code mannschaft.websocket.relay.enabled}・既定 OFF。
 * 設計書: docs/architecture/websocket_external_broker_valkey.md）。</p>
 *
 * <p><b>ブローカー設定の一本化（同設計書 §2.1）</b>: 同一コンテキストの全
 * {@code WebSocketMessageBrokerConfigurer} は単一の {@code MessageBrokerRegistry} に
 * マージされるため、{@code enableSimpleBroker}・{@code setApplicationDestinationPrefixes}・
 * {@code setUserDestinationPrefix} の宣言は<b>本クラスのみ</b>で行う
 * （{@code SignageWebSocketConfig} はエンドポイント登録のみ。二重宣言すると順序依存で
 * {@code /queue} が脱落しユーザー宛配信が全滅する — red テストで実証済み）。</p>
 *
 * <p>{@link WebSocketAuthChannelInterceptor} を inbound チャンネルに登録し、
 * STOMP CONNECT 時の認証ソース確定（有効 Bearer ＞ Cookie 認証ハンドシェイク ＞ 匿名）と
 * STOMP Principal 確立（{@code SimpUserRegistry} 登録・同設計書 §2.3 / §2.3.1）を行う。
 * 拒否時は {@link StompErrorCodeErrorHandler} が ERROR フレームの {@code x-error-code} に
 * 理由コードを載せる（§2.3.2）。</p>
 *
 * <p>さらに {@link MatchLiveSubscriptionInterceptor} を<b>認証インターセプタの後段</b>に登録し、
 * F08.10 ライブ観戦トピック（{@code /topic/matches/{matchId}/live}）の SUBSCRIBE 認可を行う
 * （CONNECT で確定した session userId を参照するため順序が重要・07 §J.3）。</p>
 *
 * <p>同様に {@link EmergencyClosureSubscriptionInterceptor} を認証インターセプタの後段に登録し、
 * F03.4+ 臨時休業確認状況トピック（{@code /topic/teams/{teamId}/emergency-closures/{closureId}/confirmations}）の
 * SUBSCRIBE 認可（当該チーム ADMIN 限定）を行う。</p>
 *
 * <p>さらに {@link ChatChannelSubscriptionInterceptor} を認証インターセプタの後段に登録し、
 * チャットチャネルトピック（{@code /topic/channels/{channelId}}）の SUBSCRIBE 認可
 * （チャネルメンバーシップ検査・非メンバー拒否）を行い、既存 IDOR を閉塞する（§2.6・AC-11）。</p>
 *
 * <p>{@link StompDestinationPolicyInterceptor} は認証の直後・各購読認可の前に置き、クライアント SEND を
 * {@code /app/} 宛てに限り、SUBSCRIBE を正規形かつ許可リストの宛先に限る（§2.7）。これにより
 * ブローカー宛て直送による偽メッセージ注入と、ワイルドカード購読による各購読認可の迂回を塞ぐ。</p>
 *
 * <p>先行リリースの範囲外機能の STOMP 閉鎖 {@link ExtendedScopeStompClosureInterceptor}（陣 A2）は、
 * inbound では<b>宛先ポリシーの直後・各業務の購読認可より前</b>、outbound では<b>先頭</b>に登録する
 * （順序の根拠は同クラスの Javadoc）。inbound の順序は「認証 → 宛先ポリシー → 閉鎖 → 各購読認可 → 購読台帳」。</p>
 *
 * <p><b>チームの公開範囲を中身の閲覧上限にする（CMP-261124-0159 PR-WS・F00 §20.5.5）</b>:
 * {@link CorkboardSubscriptionInterceptor} でコルクボードの購読を認可し、inbound の最後段の {@link StompSubscriptionLedger} が
 * 成立した購読を記録する。outbound の {@link TeamContentOutboundGuardInterceptor} は、チームに帰属しうる宛先への MESSAGE を
 * 送る直前に購読者の受信資格を確かめ（メモ・世代番号つき）、非公開化・除名・退会・ロール変更・ACL 変更の後の配送を落とす。</p>
 */
@Configuration
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final WebSocketAuthChannelInterceptor authChannelInterceptor;
    private final StompDestinationPolicyInterceptor destinationPolicyInterceptor;
    private final ExtendedScopeStompClosureInterceptor extendedScopeStompClosureInterceptor;
    private final MatchLiveSubscriptionInterceptor matchLiveSubscriptionInterceptor;
    private final EmergencyClosureSubscriptionInterceptor emergencyClosureSubscriptionInterceptor;
    private final ChatChannelSubscriptionInterceptor chatChannelSubscriptionInterceptor;
    private final CorkboardSubscriptionInterceptor corkboardSubscriptionInterceptor;
    private final StompSubscriptionLedger stompSubscriptionLedger;
    private final TeamContentOutboundGuardInterceptor teamContentOutboundGuardInterceptor;
    private final SignageSubscriptionInterceptor signageSubscriptionInterceptor;
    private final SignageDeliveryInterceptor signageDeliveryInterceptor;
    private final SignagePeerHandshakeInterceptor signagePeerHandshakeInterceptor;

    /** F10.1 メンテナンス中の送信の不受理（任意注入。縮小構成では Bean が無い）。 */
    private MaintenanceStompSendInterceptor maintenanceStompSendInterceptor;

    @Autowired(required = false)
    public void setMaintenanceStompSendInterceptor(MaintenanceStompSendInterceptor maintenanceStompSendInterceptor) {
        this.maintenanceStompSendInterceptor = maintenanceStompSendInterceptor;
    }

    /**
     * WebSocket ハンドシェイクで許可するオリジン。{@code CorsConfig} と同じプロパティを使用し、
     * 未設定時は開発用デフォルト値（localhost:3000 / localhost:8080）を使用する。
     *
     * <p>設計書: docs/security/01_authorization_baseline.md §5 / docs/security/03_security_headers_and_csp.md §6</p>
     */
    @Value("${mannschaft.allowed-origins:http://localhost:3000,http://localhost:8080}")
    private String allowedOrigins;

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        // クライアントが購読するプレフィックス（/topic: ブロードキャスト、/queue: ユーザー個別）
        config.enableSimpleBroker("/topic", "/queue");
        // クライアントが送信するプレフィックス
        config.setApplicationDestinationPrefixes("/app");
        // ユーザー個別通知のプレフィックス（/user/{userId}/queue/notifications）
        config.setUserDestinationPrefix("/user");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // WebSocketエンドポイント。SockJS fallback対応。
        // 許可オリジンは CorsConfig と同じ環境変数から取得し、ワイルドカード "*" は使用しない（CSRF 対策）。
        String[] origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
        registry.addEndpoint("/ws")
                .addInterceptors(signagePeerHandshakeInterceptor)
                .setAllowedOriginPatterns(origins)
                .withSockJS();
        // 拒否理由を ERROR フレームの x-error-code に載せる共通エラーハンドラ（設計書 §2.3.2・CMP-261104-0337）。
        // STOMP サブプロトコルハンドラは全エンドポイント共有のため /ws/signage にも効く。
        registry.setErrorHandler(new StompErrorCodeErrorHandler());
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        // 認証（CONNECT で session userId を確定）→ 宛先ポリシー（SEND・SUBSCRIBE の宛先の形を許可リストで縛る）
        // → 購読認可（SUBSCRIBE で各トピックの認可検証）の順で登録する。
        // 購読認可は CONNECT 時に確定した session userId を参照するため、必ず認証の後段に置く（07 §J.3）。
        // 宛先ポリシーは各購読認可の前提（宛先が具体的な 1 つであること）を保証するため、それらより前に置く（§2.7）。
        // 範囲外機能の閉鎖（陣 A2）は宛先ポリシーの直後・各購読認可より前に置く。閉じた機能は誰が購読しても
        // FEATURE_DISABLED に揃え、業務側の FORBIDDEN 等で権限の有無・対象の存在を漏らさないため。
        // 順序は「認証 → 宛先ポリシー → 閉鎖 → 各購読認可 → 購読台帳」とする。
        // 購読台帳（CMP-261124-0159 PR-WS）は全ての購読認可を通った SUBSCRIBE だけを記録するため最後段に置く。
        // メンテナンス中の送信の不受理（F10.1）は宛先ポリシーの直後に置き、業務の処理へ届く前に止める。
        List<ChannelInterceptor> interceptors = new ArrayList<>(List.of(
                authChannelInterceptor,
                destinationPolicyInterceptor,
                extendedScopeStompClosureInterceptor,
                matchLiveSubscriptionInterceptor,
                emergencyClosureSubscriptionInterceptor,
                chatChannelSubscriptionInterceptor,
                corkboardSubscriptionInterceptor,
                signageSubscriptionInterceptor,
                stompSubscriptionLedger));
        if (maintenanceStompSendInterceptor != null) {
            interceptors.add(interceptors.indexOf(destinationPolicyInterceptor) + 1, maintenanceStompSendInterceptor);
        }
        registration.interceptors(interceptors.toArray(ChannelInterceptor[]::new));
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        // 範囲外機能の閉鎖（陣 A2）を先頭に置き、閉鎖中の範囲外宛先への配信を後段の加工より前に捨てる。
        // チームに帰属しうる宛先の送出ガード（CMP-261124-0159 PR-WS）は閉鎖の後に置く（閉鎖中の宛先は判定せずに捨てる）。
        registration.interceptors(extendedScopeStompClosureInterceptor.forOutbound(), signageDeliveryInterceptor,
                teamContentOutboundGuardInterceptor);
    }
}
