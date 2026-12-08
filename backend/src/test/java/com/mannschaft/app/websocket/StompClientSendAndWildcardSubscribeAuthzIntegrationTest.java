package com.mannschaft.app.websocket;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.service.ChatChannelEventPublisher;
import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.ConnectionLostException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * STOMP 認可の欠陥（クライアントからのブローカー直送・ワイルドカード購読・サーバ専用コマンドの偽造・
 * チャネルイベントの無認可購読・入力中通知の無所属配信）を実接続で検証する統合テスト。
 *
 * <ul>
 *   <li><b>クライアント SEND の直送</b>: SimpleBroker は {@code /topic}・{@code /queue} 宛てのクライアント SEND を
 *       そのまま購読者へ配る。偽チャット・偽通知の注入（なりすまし）になる。</li>
 *   <li><b>サーバ専用コマンドの偽造</b>: {@code StompDecoder} はクライアントが送った {@code MESSAGE} フレームを拒まず、
 *       その型（{@code SimpMessageType.MESSAGE}）のまま SimpleBroker・{@code UserDestinationMessageHandler} が配る。
 *       SEND だけを見る検査はこれで迂回される。</li>
 *   <li><b>Ant パターン購読</b>: {@code DefaultSubscriptionRegistry} は {@code *}・{@code **}・{@code ?} を含む購読を
 *       受け付けて照合する。厳密一致の購読認可を迂回して他チャネル等の配信を受け取れうる。</li>
 *   <li><b>チャネルイベント</b>: {@code /topic/channels/{id}/events} は非メンバーでも購読できると、
 *       非公開チャネル・DM の存在、削除・アーカイブ、kick された userId が漏れる。</li>
 *   <li><b>入力中通知</b>: {@code /app/chat.typing} が送信者の所属を見ないと、非メンバーが任意チャネルへ TYPING を配れる。</li>
 * </ul>
 *
 * <p>「届かないこと」は、攻撃側が拒否の ERROR（{@code x-error-code}）を受けたことと、同じ宛先への正規の配信
 * （陽性対照）が被害者へ届いたことを確かめてから否定する。固定時間の待ちは使わない。</p>
 *
 * <p><b>経緯</b>: 修正前（origin/main 6d10813f・2026-12-04）は SEND 直送とワイルドカード購読の 12 件中 11 件が red。
 * inbound の宛先ポリシー {@code StompDestinationPolicyInterceptor} で green 化した。続く独立検分で、生の
 * {@code MESSAGE} フレームによる注入（SEND 限定の検査の迂回）が見つかり、本テストの「サーバ専用コマンド」群で
 * 修正前に red（被害者へ偽メッセージが届き、ERROR は返らない）を確認してから、ポリシーを
 * {@code SimpMessageType} ベースに改めて green 化した（設計書 websocket_external_broker_valkey.md §2.7）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("STOMP 認可: クライアント直送・サーバ専用コマンド・ワイルドカード購読・チャネルイベント・入力中通知")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class StompClientSendAndWildcardSubscribeAuthzIntegrationTest extends AbstractMySqlIntegrationTest {

    /** チャネルのメンバー（被害者）。seed と衝突しない大きな値。 */
    private static final long VICTIM_USER_ID = 990_201L;

    /** どのチャネルにも属さない攻撃者。 */
    private static final long ATTACKER_USER_ID = 990_202L;

    /** 非同期の到着・拒否を待つ上限。 */
    private static final Duration WAIT = Duration.ofSeconds(10);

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

    @Autowired
    private ChatChannelEventPublisher chatChannelEventPublisher;

    /** inbound（クライアント受信）の実行器。入力中通知の処理完了を待つために使う。 */
    @Autowired
    @Qualifier("clientInboundChannelExecutor")
    private ThreadPoolTaskExecutor clientInboundChannelExecutor;

    /** outbound（クライアント送信）の実行器。配信の書き出し完了を待つために使う。 */
    @Autowired
    @Qualifier("clientOutboundChannelExecutor")
    private ThreadPoolTaskExecutor clientOutboundChannelExecutor;

    private WebSocketStompClient stompClient;

    private final List<Client> clients = new ArrayList<>();

    private final List<WebSocketSession> rawSessions = new ArrayList<>();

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
    void tearDown() throws Exception {
        try {
            for (Client client : clients) {
                closeClient(client);
            }
        } finally {
            clients.clear();
            cleanUpRawSessionsClientAndChannel();
        }
    }

    /**
     * STOMP クライアントを後始末する。
     *
     * <p>サーバは ERROR フレームを送った直後に WebSocket を閉じる（{@code StompSubProtocolHandler} が
     * {@code CloseStatus.PROTOCOL_ERROR} で close）。クライアント側の {@code isConnected()} はその切断通知
     * （{@code afterConnectionClosed}）が処理されるまで true のままなので、ERROR を受けた直後に
     * {@code isConnected()} を見て {@code disconnect()} すると、閉じ終わった WebSocket へ DISCONNECT を書き込んで
     * {@code MessageDeliveryException}（原因: "WebSocket session has been closed"）になる競合がある。
     * そこで ERROR を受けたセッションには DISCONNECT を送らず、サーバ側の切断（{@link ConnectionLostException}）が
     * 届くのを待つ。期限内に届かなければ「ERROR 後にサーバが接続を閉じない」不具合なので、待ちの失敗をそのまま表に出す。</p>
     */
    private static void closeClient(Client client) throws Exception {
        if (client.serverError().isDone()) {
            client.connectionLost().get(WAIT.toSeconds(), TimeUnit.SECONDS);
            return;
        }
        if (client.session().isConnected()) {
            client.session().disconnect();
        }
    }

    private void cleanUpRawSessionsClientAndChannel() throws Exception {
        for (WebSocketSession ws : rawSessions) {
            if (ws.isOpen()) {
                ws.close();
            }
        }
        rawSessions.clear();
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
    @DisplayName("クライアントからブローカー宛先への SEND 直送")
    class ClientSendToBrokerDestination {

        @Test
        @DisplayName("非メンバーが /topic/channels/{id} へ SEND すると FORBIDDEN で拒否され、被害者には正規の配信だけが届く")
        void 非メンバーのSENDは拒否され偽チャットが届かない() throws Exception {
            String destination = channelTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));
            Client attacker = connect(token(ATTACKER_USER_ID));

            String forged = "FORGED-" + UUID.randomUUID();
            attacker.session().send(destination, forgedPayload(forged));

            assertRejectedAndOnlyControlDelivered(attacker.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishTo(destination), forged);
        }

        @Test
        @DisplayName("匿名接続が /topic/channels/{id} へ SEND すると FORBIDDEN で拒否され、偽チャットは届かない")
        void 匿名のSENDは拒否され偽チャットが届かない() throws Exception {
            String destination = channelTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));
            Client anonymous = connect(null);

            String forged = "FORGED-" + UUID.randomUUID();
            anonymous.session().send(destination, forgedPayload(forged));

            assertRejectedAndOnlyControlDelivered(anonymous.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishTo(destination), forged);
        }

        @Test
        @DisplayName("他人が /user/{被害者}/queue/notifications へ SEND すると FORBIDDEN で拒否され、偽通知は届かない")
        void 他人のSENDは拒否され偽通知が届かない() throws Exception {
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), "/user/queue/notifications",
                    publishToVictimUser());
            Client attacker = connect(token(ATTACKER_USER_ID));

            String forged = "FORGED-" + UUID.randomUUID();
            attacker.session().send("/user/" + VICTIM_USER_ID + "/queue/notifications", forgedPayload(forged));

            assertRejectedAndOnlyControlDelivered(attacker.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishToVictimUser(), forged);
        }

        @Test
        @DisplayName("非メンバーが /topic/channels/{id}/events へ SEND すると FORBIDDEN で拒否され、偽イベントは届かない")
        void イベント宛てのSENDは拒否され偽イベントが届かない() throws Exception {
            String destination = channelEventsTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));
            Client attacker = connect(token(ATTACKER_USER_ID));

            String forged = "FORGED-" + UUID.randomUUID();
            attacker.session().send(destination, forgedPayload(forged));

            assertRejectedAndOnlyControlDelivered(attacker.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishTo(destination), forged);
        }
    }

    @Nested
    @DisplayName("クライアントが送るサーバ専用コマンド（生の WebSocket テキストフレーム）")
    class ClientServerOnlyCommand {

        @Test
        @DisplayName("MESSAGE フレームを /topic/channels/{id} へ送ると FORBIDDEN の ERROR を受け、被害者に偽チャットは届かない")
        void MESSAGEフレームでチャネルへ偽チャットを注入できない() throws Exception {
            String destination = channelTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));
            RawStomp attacker = rawConnect(token(ATTACKER_USER_ID));

            String forged = "FORGED-" + UUID.randomUUID();
            attacker.sendMessageFrame(destination, forged);

            assertRejectedAndOnlyControlDelivered(attacker.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishTo(destination), forged);
        }

        @Test
        @DisplayName("MESSAGE フレームを /user/{被害者}/queue/notifications へ送ると FORBIDDEN の ERROR を受け、偽通知は届かない")
        void MESSAGEフレームで被害者へ偽通知を注入できない() throws Exception {
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), "/user/queue/notifications",
                    publishToVictimUser());
            RawStomp attacker = rawConnect(token(ATTACKER_USER_ID));

            String forged = "FORGED-" + UUID.randomUUID();
            attacker.sendMessageFrame("/user/" + VICTIM_USER_ID + "/queue/notifications", forged);

            assertRejectedAndOnlyControlDelivered(attacker.awaitErrorCode(), StompErrorCode.FORBIDDEN,
                    victim, publishToVictimUser(), forged);
        }
    }

    @Nested
    @DisplayName("Ant パターン（ワイルドカード）購読による認可の迂回")
    class WildcardSubscription {

        @Test
        @DisplayName("非メンバーが /topic/channels/* を購読すると INVALID_DESTINATION で拒否され、他チャネルの本文は届かない")
        void 単一階層ワイルドカードでチャネル本文が漏れない() throws Exception {
            assertWildcardRejected("/topic/channels/*", channelTopic());
        }

        @Test
        @DisplayName("非メンバーが /topic/channels/** を購読すると拒否され、他チャネルの本文は届かない")
        void 多階層ワイルドカードでチャネル本文が漏れない() throws Exception {
            assertWildcardRejected("/topic/channels/**", channelTopic());
        }

        @Test
        @DisplayName("非メンバーが /topic/channels/{id}? 等の ? パターンで購読すると拒否され、本文は届かない")
        void 疑問符パターンでチャネル本文が漏れない() throws Exception {
            String id = String.valueOf(channelId);
            assertWildcardRejected("/topic/channels/" + id.substring(0, id.length() - 1) + "?", channelTopic());
        }

        @Test
        @DisplayName("/topic/matches/*/live を購読すると拒否され、試合のライブ配信は届かない")
        void 試合ライブをワイルドカードで盗聴できない() throws Exception {
            assertWildcardRejected("/topic/matches/*/live", "/topic/matches/" + UUID.randomUUID() + "/live");
        }

        @Test
        @DisplayName("/topic/teams/*/emergency-closures/*/confirmations を購読すると拒否され、他チームの確認状況は届かない")
        void 臨時休業確認状況をワイルドカードで盗聴できない() throws Exception {
            assertWildcardRejected("/topic/teams/*/emergency-closures/*/confirmations",
                    "/topic/teams/990901/emergency-closures/990902/confirmations");
        }

        @Test
        @DisplayName("/topic/** を購読すると拒否され、チャットの本文は届かない")
        void トピック全体のワイルドカードでチャットが漏れない() throws Exception {
            assertWildcardRejected("/topic/**", channelTopic());
        }

        @Test
        @DisplayName("/queue/** を購読すると拒否され、他人のユーザー宛通知は届かない")
        void キュー全体のワイルドカードで他人の通知が漏れない() throws Exception {
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), "/user/queue/notifications",
                    publishToVictimUser());
            Client attacker = connect(token(ATTACKER_USER_ID));
            Inbox attackerInbox = new Inbox();
            attacker.session().subscribe("/queue/**", attackerInbox);

            assertThat(attacker.awaitErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION.name());
            String secret = "PRIVATE-" + UUID.randomUUID();
            publishToVictimUser().accept(secret);
            victim.awaitMarker(secret);
            assertThat(attackerInbox.contains(secret))
                    .as("/queue/** 購読で他人のユーザー宛通知を受け取れてはならない").isFalse();
        }

        @Test
        @DisplayName("対照: /topic/signage/** の購読は拒否され、/topic/** 購読でも掲示配信は届かない")
        void 掲示はワイルドカードでも漏れない() throws Exception {
            Client attacker = connect(token(ATTACKER_USER_ID));
            attacker.session().subscribe("/topic/signage/**", new Inbox());
            assertThat(attacker.awaitErrorCode()).as("掲示名前空間のワイルドカード購読は拒否される")
                    .isEqualTo(StompErrorCode.INVALID_DESTINATION.name());

            assertWildcardRejected("/topic/**", "/topic/signage/990903/update");
        }

        /**
         * 攻撃者（非メンバー・認証済み）の {@code pattern} 購読が INVALID_DESTINATION で拒否され、
         * サーバが {@code concreteDestination} へ配信しても攻撃者に届かないことを確かめる。
         * 陽性対照として、続けて被害者のチャネルへ正規の配信を行い、その到着を待ってから否定を確認する。
         */
        private void assertWildcardRejected(String pattern, String concreteDestination) throws Exception {
            String control = channelTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), control, publishTo(control));
            Client attacker = connect(token(ATTACKER_USER_ID));
            Inbox attackerInbox = new Inbox();
            attacker.session().subscribe(pattern, attackerInbox);

            assertThat(attacker.awaitErrorCode()).as("購読パターン %s は拒否される", pattern)
                    .isEqualTo(StompErrorCode.INVALID_DESTINATION.name());

            String probe = "WILDCARD-PROBE-" + UUID.randomUUID();
            publishTo(concreteDestination).accept(probe);
            String controlMarker = "CONTROL-" + UUID.randomUUID();
            publishTo(control).accept(controlMarker);
            victim.awaitMarker(controlMarker);
            assertThat(attackerInbox.contains(probe))
                    .as("購読パターン %s で %s 宛ての配信を受け取れてはならない", pattern, concreteDestination)
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("チャネルイベント（/topic/channels/{id}/events）の購読認可")
    class ChannelEventsSubscription {

        @Test
        @DisplayName("非メンバーの events 購読は FORBIDDEN で拒否され、削除・kick のイベントは届かない")
        void 非メンバーはイベントを購読できない() throws Exception {
            String destination = channelEventsTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));
            Client attacker = connect(token(ATTACKER_USER_ID));
            Inbox attackerInbox = new Inbox();
            attacker.session().subscribe(destination, attackerInbox);

            assertThat(attacker.awaitErrorCode()).isEqualTo(StompErrorCode.FORBIDDEN.name());
            chatChannelEventPublisher.publishMemberKicked(channelId, 990_299L);
            victim.awaitMarker("990299");
            assertThat(attackerInbox.contains("MEMBER_KICKED"))
                    .as("非メンバーが kick された userId を受け取れてはならない").isFalse();
        }

        @Test
        @DisplayName("匿名の events 購読は UNAUTHENTICATED で拒否される")
        void 匿名はイベントを購読できない() throws Exception {
            Client anonymous = connect(null);
            anonymous.session().subscribe(channelEventsTopic(), new Inbox());

            assertThat(anonymous.awaitErrorCode()).isEqualTo(StompErrorCode.UNAUTHENTICATED.name());
        }

        @Test
        @DisplayName("メンバーは events を購読でき、kick された本人も既存購読で MEMBER_KICKED を受け取る")
        void kickされた本人は既存購読でMEMBER_KICKEDを受け取る() throws Exception {
            String destination = channelEventsTopic();
            Inbox victim = subscribeReady(connect(token(VICTIM_USER_ID)), destination, publishTo(destination));

            // kick と同じく、メンバー行を消してから kick イベントを配る（認可は SUBSCRIBE 時だけなので既存購読は残る）。
            chatChannelMemberRepository.findAll().stream()
                    .filter(m -> channelId.equals(m.getChannelId()) && m.getUserId().equals(VICTIM_USER_ID))
                    .forEach(chatChannelMemberRepository::delete);
            chatChannelEventPublisher.publishMemberKicked(channelId, VICTIM_USER_ID);

            victim.awaitMarker("MEMBER_KICKED");
            assertThat(victim.contains(String.valueOf(VICTIM_USER_ID))).isTrue();
        }
    }

    @Nested
    @DisplayName("入力中通知（/app/chat.typing）の所属検査")
    class TypingMembership {

        @Test
        @DisplayName("非メンバーの chat.typing は配信されず、メンバーの chat.typing は配信される")
        void 非メンバーの入力中通知は配信されない() throws Exception {
            String destination = channelTopic();
            Client victimClient = connect(token(VICTIM_USER_ID));
            Inbox victim = subscribeReady(victimClient, destination, publishTo(destination));
            Client attacker = connect(token(ATTACKER_USER_ID));

            attacker.session().send("/app/chat.typing", Map.of("channelId", channelId));
            // 順序の担保: 同じ攻撃者セッションで ERROR を返す操作（許可リスト外の SUBSCRIBE）を続けて送り、その ERROR を待つ。
            // 受信フレームは届いた順に inbound へ載るため、ERROR が返った時点で TYPING は inbound の実行器へ投入済み。
            attacker.session().subscribe("/topic/not-allowed-" + UUID.randomUUID(), new Inbox());
            assertThat(attacker.awaitErrorCode()).as("順序の目印: 許可リスト外の購読は拒否される")
                    .isEqualTo(StompErrorCode.INVALID_DESTINATION.name());
            // inbound の実行器（@MessageMapping の処理）と outbound の実行器（購読者への書き出し）が空くまで待ち、
            // 攻撃者の TYPING の処理（配信するならその書き出し）を終わらせてから陽性対照を送る。
            awaitIdle(clientInboundChannelExecutor);
            awaitIdle(clientOutboundChannelExecutor);

            // 陽性対照: メンバー本人の入力中通知は同じチャネルへ配信される（攻撃者の TYPING より後に送る）。
            victimClient.session().send("/app/chat.typing", Map.of("channelId", channelId));

            await().atMost(WAIT).untilAsserted(() ->
                    assertThat(victim.texts()).anySatisfy(t -> assertThat(t)
                            .contains("TYPING").contains(String.valueOf(VICTIM_USER_ID))));
            assertThat(victim.texts())
                    .as("非メンバーの入力中通知がチャネルへ配信されてはならない")
                    .noneSatisfy(t -> assertThat(t).contains("TYPING").contains(String.valueOf(ATTACKER_USER_ID)));
        }

        /** 実行器の処理中・待ち行列がともに空になるまで待つ。 */
        private void awaitIdle(ThreadPoolTaskExecutor executor) {
            await().atMost(WAIT).pollInterval(Duration.ofMillis(50)).until(() ->
                    executor.getActiveCount() == 0 && executor.getThreadPoolExecutor().getQueue().isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 補助
    // ------------------------------------------------------------------

    private String channelTopic() {
        return "/topic/channels/" + channelId;
    }

    private String channelEventsTopic() {
        return channelTopic() + "/events";
    }

    private String token(long userId) {
        return authTokenService.issueAccessToken(userId, List.of("USER"));
    }

    private static Map<String, Object> forgedPayload(String marker) {
        return Map.of("type", "MESSAGE_CREATED",
                "data", Map.of("id", 9_990_999L, "senderId", VICTIM_USER_ID, "body", marker));
    }

    /** サーバからの正規の配信（{@code destination} 宛て）。 */
    private Consumer<String> publishTo(String destination) {
        return marker -> messagingTemplate.convertAndSend(destination, Map.of("type", "PROBE", "text", marker));
    }

    /** サーバからの被害者宛て通知（{@code /user/{被害者}/queue/notifications}）。 */
    private Consumer<String> publishToVictimUser() {
        return marker -> messagingTemplate.convertAndSendToUser(String.valueOf(VICTIM_USER_ID),
                "/queue/notifications", Map.of("type", "SYSTEM", "title", marker));
    }

    /**
     * 攻撃側が {@code expected} の ERROR を受けたこと、続く正規の配信（陽性対照）が被害者へ届いたこと、
     * その上で被害者へ偽の {@code forged} が届いていないことを確かめる。
     */
    private static void assertRejectedAndOnlyControlDelivered(String attackerErrorCode, StompErrorCode expected,
                                                              Inbox victim, Consumer<String> publishControl,
                                                              String forged) {
        String control = "CONTROL-" + UUID.randomUUID();
        publishControl.accept(control);
        victim.awaitMarker(control);
        assertThat(victim.contains(forged))
                .as("クライアントからの偽メッセージが被害者へ届いてはならない（受信=%s）", victim.texts())
                .isFalse();
        assertThat(attackerErrorCode).as("攻撃側は %s の ERROR を受ける", expected).isEqualTo(expected.name());
    }

    /**
     * {@code destination} を購読し、サーバからの配信が実際に届くまで待つ（購読がブローカーに載ったことの確認）。
     * 待つ間は毎回新しい合図を配り、どれか 1 つが届けば成立とする。
     */
    private static Inbox subscribeReady(Client client, String destination, Consumer<String> publish) {
        Inbox inbox = new Inbox();
        client.session().subscribe(destination, inbox);
        await().atMost(WAIT).pollInterval(Duration.ofMillis(200)).until(() -> {
            publish.accept("CANARY-" + UUID.randomUUID());
            return inbox.contains("CANARY-");
        });
        return inbox;
    }

    /** 実 STOMP クライアントで CONNECT する。{@code bearerToken} が null なら匿名 CONNECT。 */
    private Client connect(String bearerToken) throws Exception {
        String url = "ws://localhost:" + port + "/ws/websocket";
        StompHeaders connectHeaders = new StompHeaders();
        if (bearerToken != null) {
            connectHeaders.add("Authorization", "Bearer " + bearerToken);
        }
        BlockingQueue<String> errors = new LinkedBlockingQueue<>();
        CompletableFuture<Void> serverError = new CompletableFuture<>();
        CompletableFuture<Void> connectionLost = new CompletableFuture<>();
        StompSessionHandlerAdapter handler = new StompSessionHandlerAdapter() {
            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                // セッションハンドラへ届くフレームは ERROR のみ。ERROR の後、サーバは接続を閉じる。
                String code = headers.getFirst(StompErrorCode.HEADER);
                errors.offer(code != null ? code : "NO-CODE");
                serverError.complete(null);
            }

            @Override
            public void handleTransportError(@NonNull StompSession session, @NonNull Throwable exception) {
                // クライアントから DISCONNECT していない接続が閉じられると ConnectionLostException で通知される。
                if (exception instanceof ConnectionLostException) {
                    connectionLost.complete(null);
                }
            }

            @Override
            public void handleException(@NonNull StompSession session, StompCommand command,
                                        @NonNull StompHeaders headers, @NonNull byte[] payload,
                                        @NonNull Throwable exception) {
                errors.offer("CLIENT-EXCEPTION:" + exception.getClass().getSimpleName());
            }
        };
        StompSession session = stompClient
                .connectAsync(url, new WebSocketHttpHeaders(), connectHeaders, handler)
                .get(5, TimeUnit.SECONDS);
        Client client = new Client(session, errors, serverError, connectionLost);
        clients.add(client);
        return client;
    }

    /**
     * 生の WebSocket で STOMP を話す攻撃側。STOMP クライアントでは送れないサーバ専用コマンドを送るために使う。
     */
    private RawStomp rawConnect(String bearerToken) throws Exception {
        BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        WebSocketSession ws = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(@NonNull WebSocketSession session, @NonNull TextMessage message) {
                frames.offer(message.getPayload());
            }
        }, "ws://localhost:" + port + "/ws/websocket").get(5, TimeUnit.SECONDS);
        rawSessions.add(ws);
        ws.sendMessage(new TextMessage("CONNECT\naccept-version:1.2\nhost:localhost\nheart-beat:0,0\n"
                + "Authorization:Bearer " + bearerToken + "\n\n\0"));
        String connected = frames.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(connected).as("前提: 生の CONNECT が成立する").isNotNull().startsWith("CONNECTED");
        return new RawStomp(ws, frames);
    }

    /**
     * @param serverError    サーバから ERROR フレームを受けたら完了する
     * @param connectionLost サーバ側から接続が閉じられたら完了する
     */
    private record Client(StompSession session, BlockingQueue<String> errors,
                          CompletableFuture<Void> serverError, CompletableFuture<Void> connectionLost) {
        /** ERROR の x-error-code を待つ。来なければ null。 */
        String awaitErrorCode() throws InterruptedException {
            return errors.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private record RawStomp(WebSocketSession ws, BlockingQueue<String> frames) {
        void sendMessageFrame(String destination, String marker) throws Exception {
            String body = "{\"type\":\"MESSAGE_CREATED\",\"data\":{\"id\":9990999,\"senderId\":" + VICTIM_USER_ID
                    + ",\"body\":\"" + marker + "\"}}";
            ws.sendMessage(new TextMessage("MESSAGE\ndestination:" + destination + "\nsubscription:forged\n"
                    + "message-id:forged-" + UUID.randomUUID() + "\ncontent-type:application/json\n\n" + body + "\0"));
        }

        /** ERROR フレームの x-error-code を待つ。来なければ null。 */
        String awaitErrorCode() throws InterruptedException {
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                String frame = frames.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (frame != null && frame.startsWith("ERROR")) {
                    for (String line : frame.split("\n")) {
                        if (line.startsWith(StompErrorCode.HEADER + ":")) {
                            return line.substring(StompErrorCode.HEADER.length() + 1);
                        }
                    }
                    return "NO-CODE";
                }
            }
            return null;
        }
    }

    /** 受信本文を文字列で積む（JSON は Map に変換されるため、その文字列表現でマーカーを探す）。 */
    private static final class Inbox implements StompFrameHandler {
        private final List<String> texts = new CopyOnWriteArrayList<>();

        @Override
        @NonNull
        public Type getPayloadType(@NonNull StompHeaders headers) {
            return Object.class;
        }

        @Override
        public void handleFrame(@NonNull StompHeaders headers, Object payload) {
            texts.add(payload instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                    : String.valueOf(payload));
        }

        boolean contains(String marker) {
            return texts.stream().anyMatch(t -> t.contains(marker));
        }

        List<String> texts() {
            return List.copyOf(texts);
        }

        void awaitMarker(String marker) {
            await().atMost(WAIT).until(() -> contains(marker));
        }
    }
}
