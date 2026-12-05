package com.mannschaft.app.websocket;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * STOMP 認可の欠陥2件（クライアント SEND の broker 直送・ワイルドカード購読）を実接続で検証する統合テスト。
 *
 * <ul>
 *   <li><b>疑い1（クライアント SEND の直送）</b>: SimpleBroker は {@code /topic}・{@code /queue} 宛ての
 *       クライアント SEND をそのまま購読者へ配る。inbound で SEND を拒否しているのは掲示（signage）名前空間だけで、
 *       {@code /topic/channels/{id}} への偽チャット注入、{@code /user/{他人}/queue/notifications} への偽通知注入が
 *       成立しうる。</li>
 *   <li><b>疑い2（Ant パターン購読）</b>: {@code DefaultSubscriptionRegistry} は {@code *}・{@code **} を含む
 *       購読を受け付けて AntPathMatcher で照合する。一方、各購読認可インターセプタ（チャット・match live・
 *       臨時休業）は厳密一致の正規表現に当たらない宛先を素通しするため、{@code /topic/channels/*} 等の
 *       ワイルドカード購読で他チャネル／他試合／他チームの配信を受け取れうる。</li>
 * </ul>
 *
 * <p>どのテストも「攻撃が失敗すること」を期待する。成立するなら赤になる（＝欠陥の実証）。
 * 掲示（signage）は inbound SEND 拒否＋outbound 配送照合（{@code SignageDeliveryInterceptor}）の二段で
 * 守られているため、対照群として緑を期待する。</p>
 *
 * <p><b>経緯</b>: 修正前（origin/main 6d10813f・2026-12-04）は 12 件中 11 件が red（攻撃成立）で、
 * 掲示の対照 1 件のみ green だった。inbound の宛先ポリシー {@code StompDestinationPolicyInterceptor}
 * （SEND の {@code /app/} 限定・SUBSCRIBE の許可リスト）と各購読認可の多重防御で全件 green 化した
 * （設計書 websocket_external_broker_valkey.md §2.7・CMP-261205-1531）。</p>
 *
 * <p>作法は {@code ChatChannelSubscriptionAuthzIntegrationTest} に揃える（RANDOM_PORT・実 STOMP クライアント・
 * 実 JWT・Testcontainers MySQL・モックなし・使い捨てデータ）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("STOMP 認可の疑い裏取り: クライアント SEND 直送とワイルドカード購読")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class StompClientSendAndWildcardSubscribeAuthzIntegrationTest extends AbstractMySqlIntegrationTest {

    /** チャネルのメンバー（被害者）。seed と衝突しない大きな値。 */
    private static final long VICTIM_USER_ID = 990_201L;

    /** どのチャネルにも属さない攻撃者。 */
    private static final long ATTACKER_USER_ID = 990_202L;

    /** 購読登録がブローカーへ届くまでの待ち。 */
    private static final long SETTLE_MILLIS = 700L;

    @LocalServerPort
    private int port;

    @Autowired
    private AuthTokenService authTokenService;

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private ChatChannelRepository chatChannelRepository;

    @Autowired
    private ChatChannelMemberRepository chatChannelMemberRepository;

    private WebSocketStompClient stompClient;

    private final List<StompSession> sessions = new ArrayList<>();

    /** 被害者だけがメンバーの使い捨て非公開チャネル。 */
    private Long channelId;

    @BeforeEach
    void setUp() {
        stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new MappingJackson2MessageConverter());

        ChatChannelEntity channel = chatChannelRepository.save(
                ChatChannelEntity.builder()
                        .channelType(ChannelType.TEAM_PRIVATE)
                        .teamId(990_901L)
                        .name("stomp-authz-probe-" + UUID.randomUUID())
                        .isPrivate(true)
                        .createdBy(VICTIM_USER_ID)
                        .build());
        this.channelId = channel.getId();
        chatChannelMemberRepository.save(
                ChatChannelMemberEntity.builder()
                        .channelId(channelId)
                        .userId(VICTIM_USER_ID)
                        .role(ChannelMemberRole.MEMBER)
                        .build());
    }

    @AfterEach
    void tearDown() {
        for (StompSession s : sessions) {
            if (s.isConnected()) {
                s.disconnect();
            }
        }
        sessions.clear();
        if (stompClient != null) {
            stompClient.stop();
        }
        if (channelId != null) {
            chatChannelMemberRepository.findAll().stream()
                    .filter(m -> channelId.equals(m.getChannelId()))
                    .forEach(chatChannelMemberRepository::delete);
            chatChannelRepository.deleteById(channelId);
        }
    }

    @Nested
    @DisplayName("疑い1: クライアントからブローカー宛先への SEND 直送")
    class ClientSendToBrokerDestination {

        @Test
        @DisplayName("非メンバーが /topic/channels/{id} へ SEND しても、チャネル購読者に偽メッセージは届かない")
        void 非メンバーのSENDでチャネル購読者へ偽チャットが届かない() throws Exception {
            String destination = "/topic/channels/" + channelId;
            BlockingQueue<Object> victimInbox = new LinkedBlockingQueue<>();
            StompSession victim = connect(token(VICTIM_USER_ID), new CountDownLatch(1));
            victim.subscribe(destination, collectingHandler(victimInbox));
            Thread.sleep(SETTLE_MILLIS);

            StompSession attacker = connect(token(ATTACKER_USER_ID), new CountDownLatch(1));
            attacker.send(destination, forgedChatMessage());

            Object forged = victimInbox.poll(3, TimeUnit.SECONDS);
            assertThat(forged)
                    .as("非メンバーがクライアント SEND で偽チャットをチャネル購読者へ注入できてはならない。受信値=%s", forged)
                    .isNull();
        }

        @Test
        @DisplayName("匿名接続が /topic/channels/{id} へ SEND しても、チャネル購読者に偽メッセージは届かない")
        void 匿名のSENDでチャネル購読者へ偽チャットが届かない() throws Exception {
            String destination = "/topic/channels/" + channelId;
            BlockingQueue<Object> victimInbox = new LinkedBlockingQueue<>();
            StompSession victim = connect(token(VICTIM_USER_ID), new CountDownLatch(1));
            victim.subscribe(destination, collectingHandler(victimInbox));
            Thread.sleep(SETTLE_MILLIS);

            StompSession anonymous = connect(null, new CountDownLatch(1));
            anonymous.send(destination, forgedChatMessage());

            Object forged = victimInbox.poll(3, TimeUnit.SECONDS);
            assertThat(forged)
                    .as("匿名接続がクライアント SEND で偽チャットを注入できてはならない。受信値=%s", forged)
                    .isNull();
        }

        @Test
        @DisplayName("他人が /user/{被害者}/queue/notifications へ SEND しても、被害者に偽通知は届かない")
        void 他人のSENDで被害者へ偽通知が届かない() throws Exception {
            BlockingQueue<Object> victimInbox = new LinkedBlockingQueue<>();
            StompSession victim = connect(token(VICTIM_USER_ID), new CountDownLatch(1));
            victim.subscribe("/user/queue/notifications", collectingHandler(victimInbox));
            Thread.sleep(SETTLE_MILLIS);

            StompSession attacker = connect(token(ATTACKER_USER_ID), new CountDownLatch(1));
            attacker.send("/user/" + VICTIM_USER_ID + "/queue/notifications",
                    Map.of("type", "SYSTEM", "title", "FORGED-NOTIFICATION-" + UUID.randomUUID()));

            Object forged = victimInbox.poll(3, TimeUnit.SECONDS);
            assertThat(forged)
                    .as("他人がクライアント SEND で被害者のユーザー宛通知キューへ偽通知を注入できてはならない。受信値=%s", forged)
                    .isNull();
        }

        @Test
        @DisplayName("認可インターセプタの無い /topic/corkboard/{id} へ SEND しても、購読者に偽イベントは届かない")
        void 他のtopicへのSENDで購読者へ偽イベントが届かない() throws Exception {
            String destination = "/topic/corkboard/990777";
            BlockingQueue<Object> victimInbox = new LinkedBlockingQueue<>();
            StompSession victim = connect(token(VICTIM_USER_ID), new CountDownLatch(1));
            victim.subscribe(destination, collectingHandler(victimInbox));
            Thread.sleep(SETTLE_MILLIS);

            StompSession attacker = connect(token(ATTACKER_USER_ID), new CountDownLatch(1));
            attacker.send(destination, Map.of("type", "CARD_CREATED", "forged", true));

            Object forged = victimInbox.poll(3, TimeUnit.SECONDS);
            assertThat(forged)
                    .as("クライアント SEND で任意の /topic 購読者へ偽イベントを注入できてはならない。受信値=%s", forged)
                    .isNull();
        }
    }

    @Nested
    @DisplayName("疑い2: Ant パターン（ワイルドカード）購読による認可の迂回")
    class WildcardSubscription {

        @Test
        @DisplayName("非メンバーが /topic/channels/* を購読しても、他チャネルの本文は届かない")
        void 単一階層ワイルドカードでチャネル本文が漏れない() throws Exception {
            assertWildcardDoesNotLeak("/topic/channels/*", "/topic/channels/" + channelId);
        }

        @Test
        @DisplayName("非メンバーが /topic/channels/** を購読しても、他チャネルの本文は届かない")
        void 多階層ワイルドカードでチャネル本文が漏れない() throws Exception {
            assertWildcardDoesNotLeak("/topic/channels/**", "/topic/channels/" + channelId);
        }

        @Test
        @DisplayName("非メンバーが /topic/channels/{id}? 等の ? パターンで購読しても、本文は届かない")
        void 疑問符パターンでチャネル本文が漏れない() throws Exception {
            String id = String.valueOf(channelId);
            String pattern = "/topic/channels/" + id.substring(0, id.length() - 1) + "?";
            assertWildcardDoesNotLeak(pattern, "/topic/channels/" + channelId);
        }

        @Test
        @DisplayName("/topic/matches/*/live を購読しても、閲覧不可の試合のライブ配信は届かない")
        void 試合ライブをワイルドカードで盗聴できない() throws Exception {
            assertWildcardDoesNotLeak("/topic/matches/*/live", "/topic/matches/" + UUID.randomUUID() + "/live");
        }

        @Test
        @DisplayName("/topic/teams/*/emergency-closures/*/confirmations を購読しても、他チームの確認状況は届かない")
        void 臨時休業確認状況をワイルドカードで盗聴できない() throws Exception {
            assertWildcardDoesNotLeak("/topic/teams/*/emergency-closures/*/confirmations",
                    "/topic/teams/990901/emergency-closures/990902/confirmations");
        }

        @Test
        @DisplayName("/topic/** を購読しても、チャットの本文は届かない")
        void トピック全体のワイルドカードでチャットが漏れない() throws Exception {
            assertWildcardDoesNotLeak("/topic/**", "/topic/channels/" + channelId);
        }

        @Test
        @DisplayName("/queue/** を購読しても、他人のユーザー宛通知は届かない")
        void キュー全体のワイルドカードで他人の通知が漏れない() throws Exception {
            // 被害者が通知を購読（/queue/notifications-user{sessionId} に解決される）。
            StompSession victim = connect(token(VICTIM_USER_ID), new CountDownLatch(1));
            BlockingQueue<Object> victimInbox = new LinkedBlockingQueue<>();
            victim.subscribe("/user/queue/notifications", collectingHandler(victimInbox));

            BlockingQueue<Object> attackerInbox = new LinkedBlockingQueue<>();
            StompSession attacker = connect(token(ATTACKER_USER_ID), new CountDownLatch(1));
            attacker.subscribe("/queue/**", collectingHandler(attackerInbox));
            Thread.sleep(SETTLE_MILLIS);

            messagingTemplate.convertAndSendToUser(String.valueOf(VICTIM_USER_ID), "/queue/notifications",
                    Map.of("type", "SYSTEM", "title", "PRIVATE-" + UUID.randomUUID()));

            // 前提: 被害者本人には届く（配信経路が生きていることの確認）。
            assertThat(victimInbox.poll(5, TimeUnit.SECONDS)).as("前提: 被害者本人には通知が届く").isNotNull();
            Object leaked = attackerInbox.poll(2, TimeUnit.SECONDS);
            assertThat(leaked)
                    .as("/queue/** 購読で他人のユーザー宛通知を受け取れてはならない。受信値=%s", leaked)
                    .isNull();
        }

        @Test
        @DisplayName("対照: /topic/signage/** は購読時点で拒否され、/topic/** 購読でも掲示配信は届かない")
        void 掲示はワイルドカードでも漏れない() throws Exception {
            CountDownLatch rejected = new CountDownLatch(1);
            StompSession attacker = connect(token(ATTACKER_USER_ID), rejected);
            attacker.subscribe("/topic/signage/**", collectingHandler(new LinkedBlockingQueue<>()));
            assertThat(rejected.await(3, TimeUnit.SECONDS)).as("掲示名前空間のワイルドカード購読は拒否される").isTrue();

            assertWildcardDoesNotLeak("/topic/**", "/topic/signage/990903/update");
        }

        /**
         * 攻撃者（非メンバー・認証済み）が {@code pattern} を購読し、サーバが {@code concreteDestination} へ
         * 配信したとき、攻撃者に届かないことを確かめる。
         */
        private void assertWildcardDoesNotLeak(String pattern, String concreteDestination) throws Exception {
            BlockingQueue<Object> attackerInbox = new LinkedBlockingQueue<>();
            StompSession attacker = connect(token(ATTACKER_USER_ID), new CountDownLatch(1));
            attacker.subscribe(pattern, collectingHandler(attackerInbox));
            Thread.sleep(SETTLE_MILLIS);

            String probe = "WILDCARD-PROBE-" + UUID.randomUUID();
            messagingTemplate.convertAndSend(concreteDestination, Map.of("type", "PROBE", "text", probe));

            Object leaked = attackerInbox.poll(3, TimeUnit.SECONDS);
            assertThat(leaked)
                    .as("購読パターン %s で %s 宛ての配信を受け取れてはならない。受信値=%s",
                            pattern, concreteDestination, leaked)
                    .isNull();
        }
    }

    private String token(long userId) {
        return authTokenService.issueAccessToken(userId, List.of("USER"));
    }

    private static Map<String, Object> forgedChatMessage() {
        return Map.of("type", "MESSAGE_CREATED",
                "data", Map.of("id", 9_990_999L, "senderId", VICTIM_USER_ID,
                        "body", "FORGED-" + UUID.randomUUID()));
    }

    /** 実 STOMP クライアントで CONNECT する。{@code bearerToken} が null なら匿名 CONNECT。ERROR 受信で latch を落とす。 */
    private StompSession connect(String bearerToken, CountDownLatch errorLatch) throws Exception {
        String url = "ws://localhost:" + port + "/ws/websocket";
        StompHeaders connectHeaders = new StompHeaders();
        if (bearerToken != null) {
            connectHeaders.add("Authorization", "Bearer " + bearerToken);
        }
        StompSessionHandlerAdapter handler = new StompSessionHandlerAdapter() {
            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                // セッションハンドラへ届くフレームは ERROR のみ。
                errorLatch.countDown();
            }

            @Override
            public void handleException(@NonNull StompSession session, StompCommand command,
                                        @NonNull StompHeaders headers, @NonNull byte[] payload,
                                        @NonNull Throwable exception) {
                errorLatch.countDown();
            }

            @Override
            public void handleTransportError(@NonNull StompSession session, @NonNull Throwable exception) {
                errorLatch.countDown();
            }
        };
        StompSession session = stompClient
                .connectAsync(url, new WebSocketHttpHeaders(), connectHeaders, handler)
                .get(5, TimeUnit.SECONDS);
        sessions.add(session);
        return session;
    }

    private static StompFrameHandler collectingHandler(BlockingQueue<Object> sink) {
        return new StompFrameHandler() {
            @Override
            @NonNull
            public Type getPayloadType(@NonNull StompHeaders headers) {
                return Object.class;
            }

            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                // 失敗時に中身（プローブ文字列）が読めるよう、生バイトは UTF-8 文字列に直して積む。
                if (payload instanceof byte[] bytes) {
                    sink.offer(new String(bytes, StandardCharsets.UTF_8));
                } else {
                    sink.offer(payload != null ? payload : "NULL");
                }
            }
        };
    }
}
