package com.mannschaft.app.websocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import com.mannschaft.app.auth.service.AuthTokenService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.event.EventListener;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.lang.NonNull;
import org.springframework.messaging.Message;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.messaging.simp.user.UserDestinationResolver;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.Transport;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * §7.2 Principal 未配線の欠陥実証（AC-5・red 先行）。
 *
 * <p>{@code WebSocketAuthChannelInterceptor} は CONNECT 時に {@code sessionAttributes.put("userId", ...)} のみで
 * {@code accessor.setUser(...)}（STOMP Principal 確立）をしていない（§2.3・実コード裏取り済み）。その結果:</p>
 * <ol>
 *   <li>{@link SimpUserRegistry} に接続ユーザーが登録されない。</li>
 *   <li>{@code convertAndSendToUser("/user/{userId}/queue/...")} が解決先 0 件で、<b>単一ノードでもユーザー宛通知が誰にも届かない</b>。</li>
 * </ol>
 *
 * <h3>原因の切り分け（憶測修正禁止・§7.2）</h3>
 * <p>まず「{@code /queue} プレフィックスがブローカーに登録済み」を独立にアサートし、
 * §2.1 の {@code configureMessageBroker} 順序依存が red の原因かどうかを切り分ける。その上でユーザー宛配信の
 * red を評価する。</p>
 *
 * <p><b>【実証所見・隊 1 への申し送り】</b> 本 red テストの初回実走で、この切り分けアサートが<b>実際に失敗</b>した
 * （ブローカー登録プレフィックスが {@code ["/topic"]} のみで {@code /queue} が欠落）。すなわち設計 §2.1 が「潜在的脆弱性」と
 * 警告した {@code configureMessageBroker} 二重呼び出しの順序依存は<b>実在</b>し、少なくとも本ブート順序では
 * {@code SignageWebSocketConfig}（{@code /topic} のみ）が後勝ちして {@code /queue} がブローカーから落ちている。
 * この状態では Principal 配線以前に {@code convertAndSendToUser}（{@code /queue} 宛）が構造的に成立しない。
 * 出陣（隊 1）は §2.1 のブローカー設定を {@code WebSocketConfig} へ<b>一本化</b>（{@code SignageWebSocketConfig} から
 * {@code configureMessageBroker} 削除）した上で、§2.3 の {@link StompPrincipal} {@code setUser} を行うこと。
 * 両者が揃って初めて本テストの全アサートが green 化する。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.websocket.WebSocketPrincipalWiringIntegrationTest#isDockerAvailable")
@DisplayName("§7.2 AC-5: STOMP Principal 配線の統合検証")
class WebSocketPrincipalWiringIntegrationTest {

    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_test")
            .withUsername("test")
            .withPassword("test")
            .withReuse(false)
            .withTmpFs(Map.of("/var/lib/mysql", "rw"));

    static {
        if (isDockerAvailable()) {
            MYSQL.start();
        }
    }

    /** Redis は本テストの対象外のため Mock 化（キャッシュ・presence 等の外部依存を遮断）。 */
    @MockitoBean
    org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @LocalServerPort
    int port;

    @Autowired
    AuthTokenService authTokenService;

    @Autowired
    SimpMessagingTemplate messagingTemplate;

    @Autowired
    SimpUserRegistry simpUserRegistry;

    @Autowired
    SimpleBrokerMessageHandler simpleBrokerMessageHandler;

    @Autowired
    UserDestinationResolver userDestinationResolver;

    private WebSocketStompClient stompClient;

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @AfterEach
    void shutdown() {
        if (stompClient != null) {
            stompClient.stop();
        }
    }

    @Test
    @DisplayName("AC-5: CONNECT 後 SimpUserRegistry に登録され、convertAndSendToUser が到達する")
    void userDestinationDelivery_requiresPrincipalWiring() throws Exception {
        long userId = 90001L;
        String jwt = authTokenService.issueAccessToken(userId, List.of("USER"));

        // ── 切り分け（green のはず）: /queue プレフィックスがブローカーに登録済みであること ──
        assertThat(simpleBrokerMessageHandler.getDestinationPrefixes())
                .as("/queue がブローカーに登録済みであること（§2.1 順序依存が red 原因でないことの切り分け）")
                .contains("/queue");

        // ── 実 STOMP CONNECT（Authorization ヘッダで JWT を渡す）──
        BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        StompSession session = connect(jwt);
        StompSession.Subscription subscription = session.subscribe(
                "/user/queue/notifications", new StompFrameHandler() {
            @Override
            public @NonNull Type getPayloadType(@NonNull StompHeaders headers) {
                return Object.class;
            }

            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                inbox.offer(payload);
            }
        });

        // ── AC-5 (1): SimpUserRegistry に接続ユーザーが登録される（Principal 未配線 → 登録されず null → red）──
        boolean registered = awaitUntil(
                () -> simpUserRegistry.getUser(String.valueOf(userId)) != null, Duration.ofSeconds(3));
        assertThat(registered)
                .as("CONNECT 後 SimpUserRegistry.getUser(userId) が非 null になること（Principal 配線後に成立）")
                .isTrue();

        // ── 同一ソース一致: Principal 名（getName）が JWT sub 由来の userId 文字列と一致すること（§2.3 是正設計 5）──
        assertThat(simpUserRegistry.getUser(String.valueOf(userId)))
                .as("登録された SimpUser の名前が userId 文字列（JWT sub 由来）であること")
                .isNotNull()
                .satisfies(u -> assertThat(u.getName()).isEqualTo(String.valueOf(userId)));

        // ── session.subscribe は非同期であり、SimpUserRegistryの購読表示だけでは
        //    SimpleBroker内部の登録完了を保証しない。実宛先への購読登録そのものを待ってから送信する。
        boolean subscribed = awaitUntil(
                () -> isBrokerSubscriptionRegistered(userId, subscription.getSubscriptionId()),
                Duration.ofSeconds(10));
        assertThat(subscribed)
                .as("/user/queue/notifications の購読がSimpleBroker内部へ登録されること")
                .isTrue();

        // ── AC-5 (2): convertAndSendToUser が当該ユーザーに到達する ──
        messagingTemplate.convertAndSendToUser(
                String.valueOf(userId), "/queue/notifications", Map.of("type", "TEST", "message", "hello"));

        Object received = inbox.poll(10, TimeUnit.SECONDS);
        assertThat(received)
                .as("ユーザー宛通知が接続中のクライアントに届くこと")
                .isNotNull();
    }

    // ─────────────────────────────────────────────────────────────
    // CMP-261104-0337 AC 0337-3: Cookie 認証ハンドシェイクの採用（B 案）
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("0337-3: Bearer 無し＋Cookie 認証ハンドシェイク → session userId＝Principal＝Cookie のユーザーで /user 通知が届く")
    void cookieOnlyHandshake_wiresPrincipalAndSessionUserIdFromSameSource() throws Exception {
        long userId = 90002L;
        String jwt = authTokenService.issueAccessToken(userId, List.of("USER"));

        StompSession session = connect(null, jwt);

        assertSubscribeSeesSameSource(session, userId);
        assertUserDestinationDelivered(session, userId);
    }

    @Test
    @DisplayName("0337-3: 空の 'Bearer ' ＋Cookie 認証ハンドシェイク → Bearer 無しと同じく Cookie のユーザーで確立")
    void emptyBearerWithCookieHandshake_wiresPrincipalAndSessionUserIdFromCookie() throws Exception {
        long userId = 90003L;
        String jwt = authTokenService.issueAccessToken(userId, List.of("USER"));

        StompSession session = connect("Bearer ", jwt);

        assertSubscribeSeesSameSource(session, userId);
        assertUserDestinationDelivered(session, userId);
    }

    @Test
    @DisplayName("0337-3: Bearer も Cookie も無い → 匿名（接続は成立し Principal・session userId とも無い）")
    void noCredentials_staysAnonymous() throws Exception {
        StompSession session = connect(null, null);
        assertThat(session.isConnected()).as("匿名でも CONNECT は成立する（匿名接続許容）").isTrue();

        String probeId = subscribeProbe(session);
        SubscribeObservation observed = SubscribeEventRecorder.await(probeId, Duration.ofSeconds(30));

        assertThat(observed).as("SUBSCRIBE がサーバに届くこと").isNotNull();
        assertThat(observed.principalName()).as("匿名セッションに Principal は無い").isNull();
        assertThat(observed.sessionUserId()).as("匿名セッションに session userId は無い").isNull();
    }

    /** 観測用の購読を SUBSCRIBE し、サーバ側で観測した Principal 名と session userId が同一ソースであることを検証する。 */
    private void assertSubscribeSeesSameSource(StompSession session, long expectedUserId) throws InterruptedException {
        String probeId = subscribeProbe(session);
        SubscribeObservation observed = SubscribeEventRecorder.await(probeId, Duration.ofSeconds(30));

        assertThat(observed).as("SUBSCRIBE がサーバに届くこと").isNotNull();
        assertThat(observed.sessionUserId())
                .as("session userId が Cookie のユーザー（購読 Interceptor が参照する値）")
                .isEqualTo(expectedUserId);
        assertThat(observed.principalName())
                .as("Principal 名が session userId と同一（同一ソース原則 §2.3）")
                .isEqualTo(String.valueOf(expectedUserId));
    }

    /** /user/queue/notifications を購読し、convertAndSendToUser が当該セッションへ届くことを検証する。 */
    private void assertUserDestinationDelivered(StompSession session, long userId) throws Exception {
        BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        StompSession.Subscription subscription = session.subscribe("/user/queue/notifications", new StompFrameHandler() {
            @Override
            public @NonNull Type getPayloadType(@NonNull StompHeaders headers) {
                return Object.class;
            }

            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                inbox.offer(payload);
            }
        });
        boolean subscribed = awaitUntil(
                () -> isBrokerSubscriptionRegistered(userId, subscription.getSubscriptionId()), Duration.ofSeconds(30));
        assertThat(subscribed).as("/user/queue/notifications の購読が Cookie のユーザー名義で登録されること").isTrue();

        messagingTemplate.convertAndSendToUser(
                String.valueOf(userId), "/queue/notifications", Map.of("type", "TEST", "message", "cookie"));
        assertThat(inbox.poll(10, TimeUnit.SECONDS)).as("Cookie 認証セッションへユーザー宛通知が届く").isNotNull();
    }

    /**
     * 観測用の購読を張り、その購読 ID を返す。購読先は宛先ポリシー（websocket_external_broker_valkey.md §2.7）の
     * 許可リスト内で、先行リリースの範囲内で必ず残り購読認可を要しないユーザー宛通知（匿名でも購読できる）。
     * 観測は一意な購読 ID で引き当てる。
     */
    private static String subscribeProbe(StompSession session) {
        String probeId = PROBE_ID_PREFIX + PROBE_IDS.incrementAndGet();
        StompHeaders headers = new StompHeaders();
        headers.setDestination("/user/queue/notifications");
        headers.setId(probeId);
        session.subscribe(headers, new StompSessionHandlerAdapter() { });
        return probeId;
    }

    /** 観測用購読 ID のプレフィックス。 */
    private static final String PROBE_ID_PREFIX = "principal-probe-";

    private static final AtomicLong PROBE_IDS = new AtomicLong();

    /** サーバ側 SUBSCRIBE 時点の Principal 名と session 属性 userId。 */
    record SubscribeObservation(String principalName, Object sessionUserId) { }

    /**
     * {@link SessionSubscribeEvent} からサーバ側の Principal と session 属性 userId を記録する試験用リスナー。
     * 購読 Interceptor が実際に参照する値（session 属性 userId）と /user 宛解決に使われる Principal を
     * 外から観測するために置く。
     */
    @TestConfiguration
    static class SubscribeEventRecorder {

        private static final Map<String, SubscribeObservation> OBSERVED = new ConcurrentHashMap<>();

        @EventListener
        public void onSubscribe(SessionSubscribeEvent event) {
            SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.wrap(event.getMessage());
            String subscriptionId = accessor.getSubscriptionId();
            if (subscriptionId == null || !subscriptionId.startsWith(PROBE_ID_PREFIX)) {
                return;
            }
            Map<String, Object> attrs = accessor.getSessionAttributes();
            Object sessionUserId = attrs == null ? null : attrs.get("userId");
            String principalName = event.getUser() == null ? null : event.getUser().getName();
            OBSERVED.put(subscriptionId, new SubscribeObservation(principalName, sessionUserId));
        }

        static SubscribeObservation await(String subscriptionId, Duration timeout) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadline) {
                SubscribeObservation observation = OBSERVED.get(subscriptionId);
                if (observation != null) {
                    return observation;
                }
                Thread.sleep(50);
            }
            return OBSERVED.get(subscriptionId);
        }
    }

    private boolean isBrokerSubscriptionRegistered(long userId, String subscriptionId) {
        Message<byte[]> userDestination = messageTo("/user/" + userId + "/queue/notifications");
        var resolved = userDestinationResolver.resolveDestination(userDestination);
        if (resolved == null) {
            return false;
        }

        return resolved.getTargetDestinations().stream().anyMatch(targetDestination -> {
            var subscriptions = simpleBrokerMessageHandler.getSubscriptionRegistry()
                    .findSubscriptions(messageTo(targetDestination));
            return subscriptions.entrySet().stream().anyMatch(entry ->
                    resolved.getSessionIds().contains(entry.getKey())
                            && entry.getValue().contains(subscriptionId));
        });
    }

    private Message<byte[]> messageTo(String destination) {
        return MessageBuilder.withPayload(new byte[0])
                .setHeader(SimpMessageHeaderAccessor.MESSAGE_TYPE_HEADER, SimpMessageType.MESSAGE)
                .setHeader(SimpMessageHeaderAccessor.DESTINATION_HEADER, destination)
                .build();
    }

    private StompSession connect(String jwt) throws Exception {
        return connect("Bearer " + jwt, null);
    }

    /**
     * 実 STOMP CONNECT。{@code authorization} が null なら Authorization ヘッダを送らない。
     * {@code cookieJwt} が非 null ならハンドシェイク HTTP に {@code access_token} Cookie を付ける
     * （ブラウザのリロード後と同じく、HttpOnly Cookie だけで認証されたハンドシェイクを再現する）。
     */
    private StompSession connect(String authorization, String cookieJwt) throws Exception {
        List<Transport> transports = List.of(new WebSocketTransport(new StandardWebSocketClient()));
        stompClient = new WebSocketStompClient(new SockJsClient(transports));
        stompClient.setMessageConverter(new MappingJackson2MessageConverter());

        WebSocketHttpHeaders handshakeHeaders = new WebSocketHttpHeaders();
        // ハンドシェイクのオリジン検査（WebSocketConfig の allowed-origins 既定）を満たす
        handshakeHeaders.add("Origin", "http://localhost:8080");
        if (cookieJwt != null) {
            handshakeHeaders.add("Cookie", "access_token=" + cookieJwt);
        }

        StompHeaders connectHeaders = new StompHeaders();
        if (authorization != null) {
            connectHeaders.add("Authorization", authorization);
        }

        String url = "http://localhost:" + port + "/ws";
        return stompClient
                .connectAsync(url, handshakeHeaders, connectHeaders, new StompSessionHandlerAdapter() { })
                .get(30, TimeUnit.SECONDS);
    }

    private boolean awaitUntil(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }
}
