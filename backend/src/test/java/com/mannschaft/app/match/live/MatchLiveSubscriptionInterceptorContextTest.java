package com.mannschaft.app.match.live;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.chat.service.ChatChannelAccessGuard;
import com.mannschaft.app.chat.ws.ChatChannelStompAccess;
import com.mannschaft.app.chat.ws.ChatChannelSubscriptionInterceptor;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.websocket.StompDestinationPolicyInterceptor;
import com.mannschaft.app.config.WebSocketAuthChannelInterceptor;
import com.mannschaft.app.config.WebSocketConfig;
import com.mannschaft.app.config.websocket.ExtendedScopeStompClosureInterceptor;
import com.mannschaft.app.match.service.MatchAccessService;
import com.mannschaft.app.reservation.ws.EmergencyClosureSubscriptionInterceptor;
import com.mannschaft.app.signage.websocket.SignageSubscriptionInterceptor;
import com.mannschaft.app.signage.websocket.SignageDeliveryInterceptor;
import com.mannschaft.app.signage.websocket.SignagePeerHandshakeInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.support.ChannelInterceptor;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * F08.10 / 07 §J.3 購読認可インターセプタを追加した {@link WebSocketConfig} の ApplicationContext
 * ロード検証（軽量・スライス）。
 *
 * <p>検証観点:</p>
 * <ul>
 *   <li>{@link MatchLiveSubscriptionInterceptor} を追加併存させても context が壊れない（Bean 解決成功）。</li>
 *   <li>inbound channel に既存 CONNECT インターセプタ（{@link WebSocketAuthChannelInterceptor}）と
 *       購読認可インターセプタが<b>この順</b>で登録される（認証 → 認可・順序が重要）。</li>
 * </ul>
 *
 * <p>重い {@code @SpringBootTest} を持ち込まず、{@code WebSocketConfig} と依存 Bean のみの最小 context で
 * 実際に起動して確証する。</p>
 * <p>掲示の追加依存はこの構成スライスでは代替する。認可の実証には使わず、
 * 掲示の実DB/実TCP契約はSignageWebSocketAuthorizationIT/SignageSocketDatabaseITが担う。</p>
 */
@DisplayName("WebSocketConfig + MatchLiveSubscriptionInterceptor ApplicationContext ロード検証 (F08.10 / 07 §J.3)")
class MatchLiveSubscriptionInterceptorContextTest {

    @Configuration
    static class ConfigSlice {

        @Bean
        WebSocketAuthChannelInterceptor authChannelInterceptor() {
            return Mockito.mock(WebSocketAuthChannelInterceptor.class);
        }

        @Bean
        StompDestinationPolicyInterceptor destinationPolicyInterceptor() {
            return new StompDestinationPolicyInterceptor();
        }

        @Bean
        ExtendedScopeStompClosureInterceptor extendedScopeStompClosureInterceptor() {
            return new ExtendedScopeStompClosureInterceptor(Mockito.mock(FeatureFlagService.class));
        }

        @Bean
        MatchLiveSubscriptionInterceptor matchLiveSubscriptionInterceptor() {
            return new MatchLiveSubscriptionInterceptor(Mockito.mock(MatchAccessService.class));
        }

        @Bean
        EmergencyClosureSubscriptionInterceptor emergencyClosureSubscriptionInterceptor() {
            return new EmergencyClosureSubscriptionInterceptor(new com.mannschaft.app.reservation.ws.EmergencyClosureStompAccess(
                Mockito.mock(AccessControlService.class), Mockito.mock(com.mannschaft.app.common.ScopeContentAccessGate.class)));
        }

        @Bean
        ChatChannelSubscriptionInterceptor chatChannelSubscriptionInterceptor() {
            return new ChatChannelSubscriptionInterceptor(new ChatChannelStompAccess(
                    Mockito.mock(ChatChannelAccessGuard.class)));
        }

        @Bean
        com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor corkboardSubscriptionInterceptor() {
            return Mockito.mock(com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor.class);
        }

        @Bean
        com.mannschaft.app.websocket.access.StompSubscriptionLedger stompSubscriptionLedger() {
            return Mockito.mock(com.mannschaft.app.websocket.access.StompSubscriptionLedger.class);
        }

        @Bean
        com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor teamContentOutboundGuardInterceptor() {
            return Mockito.mock(com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor.class);
        }

        @Bean
        SignageSubscriptionInterceptor signageSubscriptionInterceptor() {
            return Mockito.mock(SignageSubscriptionInterceptor.class);
        }

        @Bean
        SignageDeliveryInterceptor signageDeliveryInterceptor() {
            return Mockito.mock(SignageDeliveryInterceptor.class);
        }

        @Bean
        SignagePeerHandshakeInterceptor signagePeerHandshakeInterceptor() {
            return Mockito.mock(SignagePeerHandshakeInterceptor.class);
        }

        @Bean
        WebSocketConfig webSocketConfig(WebSocketAuthChannelInterceptor auth,
                                        StompDestinationPolicyInterceptor policy,
                                        ExtendedScopeStompClosureInterceptor extendedScope,
                                        MatchLiveSubscriptionInterceptor sub,
                                        EmergencyClosureSubscriptionInterceptor closureSub,
                                        ChatChannelSubscriptionInterceptor chatSub,
                                        com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor corkboardSub,
                                        com.mannschaft.app.websocket.access.StompSubscriptionLedger ledger,
                                        com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor guard,
                                        SignageSubscriptionInterceptor signageSub,
                                        SignageDeliveryInterceptor signageDelivery,
                                        SignagePeerHandshakeInterceptor signagePeer) {
            return new WebSocketConfig(auth, policy, extendedScope, sub, closureSub, chatSub, corkboardSub, ledger, guard,
                    signageSub, signageDelivery, signagePeer);
        }
    }

    @Test
    @DisplayName("購読認可インターセプタ追加併存で context が起動し WebSocketConfig が解決できる")
    void contextロード成功() {
        assertThatCode(() -> {
            try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(ConfigSlice.class)) {
                assertThat(ctx.getBean(WebSocketConfig.class)).isNotNull();
                assertThat(ctx.getBean(WebSocketAuthChannelInterceptor.class)).isNotNull();
                assertThat(ctx.getBean(MatchLiveSubscriptionInterceptor.class)).isNotNull();
                assertThat(ctx.getBean(EmergencyClosureSubscriptionInterceptor.class)).isNotNull();
                assertThat(ctx.getBean(ChatChannelSubscriptionInterceptor.class)).isNotNull();
            }
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("inbound channel に認証 → 宛先ポリシー → 範囲外閉鎖 → match live認可 → 臨時休業認可 → チャット → コルクボード → 掲示認可 → 購読台帳の順で9つが登録される")
    void inboundChannelに認証の後段で購読認可が登録される() {
        WebSocketAuthChannelInterceptor auth = Mockito.mock(WebSocketAuthChannelInterceptor.class);
        MatchLiveSubscriptionInterceptor sub =
                new MatchLiveSubscriptionInterceptor(Mockito.mock(MatchAccessService.class));
        EmergencyClosureSubscriptionInterceptor closureSub =
                new EmergencyClosureSubscriptionInterceptor(new com.mannschaft.app.reservation.ws.EmergencyClosureStompAccess(
                Mockito.mock(AccessControlService.class), Mockito.mock(com.mannschaft.app.common.ScopeContentAccessGate.class)));
        ChatChannelSubscriptionInterceptor chatSub =
                new ChatChannelSubscriptionInterceptor(new ChatChannelStompAccess(
                        Mockito.mock(ChatChannelAccessGuard.class)));
        SignageSubscriptionInterceptor signageSub = Mockito.mock(SignageSubscriptionInterceptor.class);
        StompDestinationPolicyInterceptor policy = new StompDestinationPolicyInterceptor();
        ExtendedScopeStompClosureInterceptor extendedScope =
                new ExtendedScopeStompClosureInterceptor(Mockito.mock(FeatureFlagService.class));
        com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor corkboardSub =
                Mockito.mock(com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor.class);
        com.mannschaft.app.websocket.access.StompSubscriptionLedger ledger =
                Mockito.mock(com.mannschaft.app.websocket.access.StompSubscriptionLedger.class);
        WebSocketConfig config = new WebSocketConfig(auth, policy, extendedScope, sub, closureSub, chatSub, corkboardSub,
                ledger, Mockito.mock(com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor.class),
                signageSub, Mockito.mock(SignageDeliveryInterceptor.class), Mockito.mock(SignagePeerHandshakeInterceptor.class));

        ChannelRegistration registration = new ChannelRegistration();
        config.configureClientInboundChannel(registration);

        List<ChannelInterceptor> interceptors = extractInterceptors(registration);
        assertThat(interceptors).hasSize(9);
        // 認証（CONNECT で userId 確定）が先、宛先ポリシー（宛先の形の許可リスト）が次、範囲外閉鎖（陣 A2）が
        // 各購読認可より前、購読認可（SUBSCRIBE）が後段に並ぶ。
        assertThat(interceptors.get(0)).isSameAs(auth);
        assertThat(interceptors.get(1)).isSameAs(policy);
        assertThat(interceptors.get(2)).isSameAs(extendedScope);
        assertThat(interceptors.get(3)).isSameAs(sub);
        assertThat(interceptors.get(4)).isSameAs(closureSub);
        assertThat(interceptors.get(5)).isSameAs(chatSub);
        assertThat(interceptors.get(6)).isSameAs(corkboardSub);
        assertThat(interceptors.get(7)).isSameAs(signageSub);
        // 購読台帳（CMP-261124-0159 PR-WS）は全ての購読認可を通った SUBSCRIBE だけを記録するため最後段
        assertThat(interceptors.get(8)).isSameAs(ledger);
    }

    @Test
    @DisplayName("outbound channel は範囲外閉鎖（陣 A2）が先頭、サイネージ配信が後段に登録される")
    void outboundChannelは範囲外閉鎖が先頭() {
        ExtendedScopeStompClosureInterceptor extendedScope =
                new ExtendedScopeStompClosureInterceptor(Mockito.mock(FeatureFlagService.class));
        SignageDeliveryInterceptor signageDelivery = Mockito.mock(SignageDeliveryInterceptor.class);
        com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor guard =
                Mockito.mock(com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor.class);
        WebSocketConfig config = new WebSocketConfig(Mockito.mock(WebSocketAuthChannelInterceptor.class),
                new StompDestinationPolicyInterceptor(),
                extendedScope, new MatchLiveSubscriptionInterceptor(Mockito.mock(MatchAccessService.class)),
                new EmergencyClosureSubscriptionInterceptor(new com.mannschaft.app.reservation.ws.EmergencyClosureStompAccess(
                Mockito.mock(AccessControlService.class), Mockito.mock(com.mannschaft.app.common.ScopeContentAccessGate.class))),
                Mockito.mock(ChatChannelSubscriptionInterceptor.class),
                Mockito.mock(com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor.class),
                Mockito.mock(com.mannschaft.app.websocket.access.StompSubscriptionLedger.class), guard,
                Mockito.mock(SignageSubscriptionInterceptor.class), signageDelivery,
                Mockito.mock(SignagePeerHandshakeInterceptor.class));

        ChannelRegistration registration = new ChannelRegistration();
        config.configureClientOutboundChannel(registration);

        List<ChannelInterceptor> interceptors = extractInterceptors(registration);
        assertThat(interceptors).hasSize(3);
        // outbound には向きが OUTBOUND の閉鎖インスタンス（inbound の Bean とは別）が先頭に入る
        assertThat(interceptors.get(0)).isInstanceOf(ExtendedScopeStompClosureInterceptor.class).isNotSameAs(extendedScope);
        assertThat(((ExtendedScopeStompClosureInterceptor) interceptors.get(0)).direction())
                .isEqualTo(ExtendedScopeStompClosureInterceptor.Direction.OUTBOUND);
        assertThat(extendedScope.direction()).isEqualTo(ExtendedScopeStompClosureInterceptor.Direction.INBOUND);
        assertThat(interceptors.get(1)).isSameAs(signageDelivery);
        // 送出ガード（CMP-261124-0159 PR-WS）は閉鎖の後
        assertThat(interceptors.get(2)).isSameAs(guard);
    }

    /** {@link ChannelRegistration#getInterceptors()}（protected）を反射で呼び出して登録済み一覧を取り出す。 */
    @SuppressWarnings("unchecked")
    private List<ChannelInterceptor> extractInterceptors(ChannelRegistration registration) {
        try {
            Method method = ChannelRegistration.class.getDeclaredMethod("getInterceptors");
            method.setAccessible(true);
            return (List<ChannelInterceptor>) method.invoke(registration);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ChannelRegistration.getInterceptors() を反射呼出できませんでした", e);
        }
    }
}
