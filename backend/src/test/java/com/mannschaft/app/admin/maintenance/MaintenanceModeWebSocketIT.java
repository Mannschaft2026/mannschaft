package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261224-2207 試練: メンテナンス中の WebSocket（AC-10）。
 *
 * <p>ハンドシェイクの 503、接続済みセッションが切れないこと、送信者へ届くエラーは、実 TCP の接続でしか観測できないため
 * RANDOM_PORT を使う。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("稼働モード: WebSocket（AC-10）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeWebSocketIT extends AbstractMySqlIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    /**
     * 送信者へエラーを届ける宛先（本人だけが購読できるユーザー宛て。{@code /user/queue/errors} で購読する）。
     */
    private static final String ERROR_QUEUE = "/queue/errors";

    @LocalServerPort private int port;
    @Autowired private ApplicationContext context;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;
    @Autowired private AuthTokenService tokens;
    @Autowired private UserRepository users;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatChannelMemberRepository channelMembers;
    @Autowired private SimpMessagingTemplate messaging;
    @Autowired @Qualifier("clientInboundChannelExecutor") private ThreadPoolTaskExecutor inbound;
    @Autowired @Qualifier("clientOutboundChannelExecutor") private ThreadPoolTaskExecutor outbound;

    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final List<StompSession> sessions = new ArrayList<>();
    private MaintenanceModeFixture mode;
    private TeamOrgFixtureHelper.CommittedTeam team;
    private WebSocketStompClient stomp;
    private long senderId;
    private long receiverId;
    private long channelId;

    @BeforeEach
    void setUp() {
        mode = new MaintenanceModeFixture(context);
        mode.enter(SystemOperationMode.NORMAL);
        stomp = new WebSocketStompClient(new StandardWebSocketClient());
        stomp.setMessageConverter(new MappingJackson2MessageConverter());
        senderId = createUser();
        receiverId = createUser();
        team = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "メンテナンス試験チーム");
        channelId = channels.save(ChatChannelEntity.builder().channelType(ChannelType.TEAM_PRIVATE).teamId(team.id())
                .name("maintenance-" + UUID.randomUUID()).isPrivate(true).createdBy(senderId).build()).getId();
        for (long userId : List.of(senderId, receiverId)) {
            channelMembers.save(ChatChannelMemberEntity.builder().channelId(channelId).userId(userId)
                    .role(ChannelMemberRole.MEMBER).build());
        }
    }

    @AfterEach
    void tearDown() {
        mode.restoreNormal();
        sessions.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
        sessions.clear();
        stomp.stop();
        awaitIdle();
        jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", channelId);
        jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channelId);
        jdbc.update("DELETE FROM chat_channels WHERE id = ?", channelId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", senderId, receiverId);
        if (team != null) {
            team.rollbackAndDelete(transactionManager, em);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-10: 両モードで、接続済みの利用者のチャット送信は保存も配信もされず、接続は切れない")
    void AC10_送信は保存も配信もされず接続は残る(SystemOperationMode target) throws Exception {
        StompSession receiver = connect(receiverId);
        Inbox received = subscribeReady(receiver, topic(), this::publishToChannel);
        StompSession sender = connect(senderId);
        String normal = "normal-" + UUID.randomUUID();
        sendChat(sender, normal);
        await().atMost(WAIT).until(() -> received.contains(normal));

        mode.enter(target);
        String blocked = "blocked-" + UUID.randomUUID();
        sendChat(sender, blocked);
        // 同じセッションの受信は届いた順に処理される。送信の後に出した購読が成立すれば、送信の判定は終わっている。
        subscribeReady(sender, topic(), this::publishToChannel);
        awaitIdle();
        mode.enter(SystemOperationMode.NORMAL);

        String after = "after-" + UUID.randomUUID();
        assertThat(sender.isConnected()).as("送信者の接続は切れない").isTrue();
        sendChat(sender, after);
        await().atMost(WAIT).until(() -> received.contains(after));
        awaitIdle();
        assertThat(savedBodies()).as("保存されたチャット").containsExactly(normal, after);
        assertThat(received.contains(blocked)).as("メンテナンス中の送信は配信されない").isFalse();
        assertThat(receiver.isConnected()).as("受信者の接続も切れない").isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-10: 両モードで、送信者にモード別のコードでエラーが届き、接続は切れない")
    void AC10_送信者にエラーが届く(SystemOperationMode target) throws Exception {
        StompSession sender = connect(senderId);
        Inbox errors = new Inbox();
        sender.subscribe("/user" + ERROR_QUEUE, errors);
        await().pollDelay(Duration.ofMillis(500)).atMost(WAIT)
                .until(() -> !sender.isConnected() || canaryArrives(errors));
        assertThat(sender.isConnected()).as("本人はエラーの宛先 /user%s を購読できる", ERROR_QUEUE).isTrue();

        mode.enter(target);
        sendChat(sender, "blocked-" + UUID.randomUUID());

        await().atMost(WAIT).untilAsserted(() -> assertThat(errors.contains(MaintenanceModeFixture.codeOf(target)))
                .as("送信者へ届いた内容: %s", errors.texts).isTrue());
        assertThat(sender.isConnected()).as("エラーの後も接続は切れない").isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-10: エラーは送信したセッションだけに届き、同じ利用者の別のセッション（別タブ）には届かない")
    void AC10_エラーは同じ利用者の別セッションに届かない(SystemOperationMode target) throws Exception {
        StompSession sender = connect(senderId);
        StompSession otherTab = connect(senderId);
        Inbox senderErrors = new Inbox();
        Inbox otherErrors = new Inbox();
        sender.subscribe("/user" + ERROR_QUEUE, senderErrors);
        otherTab.subscribe("/user" + ERROR_QUEUE, otherErrors);
        // 対照: 利用者宛てなら両方のセッションに届く（別タブの購読も成立している）。
        await().atMost(WAIT).pollInterval(Duration.ofMillis(200)).until(() ->
                canaryArrives(senderErrors) && otherErrors.contains("CANARY"));

        mode.enter(target);
        sendChat(sender, "blocked-" + UUID.randomUUID());

        String code = MaintenanceModeFixture.codeOf(target);
        await().atMost(WAIT).until(() -> senderErrors.contains(code));
        // 別タブへも配信が続いていることを後続の合図で確かめてから、エラーが届いていないことを見る。
        messaging.convertAndSendToUser(String.valueOf(senderId), ERROR_QUEUE, Map.of("text", "AFTER"));
        await().atMost(WAIT).until(() -> otherErrors.contains("AFTER"));
        awaitIdle();
        assertThat(otherErrors.contains(code)).as("別タブへ届いた内容: %s", otherErrors.texts).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/ws/websocket", "/ws/signage/websocket"})
    @DisplayName("AC-10: 全面停止中の新規接続は 503、閲覧のみの間は接続できる")
    void AC10_全面停止中の新規接続は503(String path) {
        int normal = handshake(path);
        mode.enter(SystemOperationMode.MAINTENANCE);
        assertThat(handshake(path)).as("全面停止中のハンドシェイク").isEqualTo(503);
        mode.enter(SystemOperationMode.READ_ONLY);
        assertThat(handshake(path)).as("閲覧のみの間は通常時と同じ").isEqualTo(normal);
    }

    @Test
    @DisplayName("AC-10: 全面停止中は SockJS の情報取得も 503")
    void AC10_全面停止中はSockJSの情報取得も503() throws Exception {
        mode.enter(SystemOperationMode.MAINTENANCE);

        HttpResponse<String> info = http.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/ws/info")).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(info.statusCode()).isEqualTo(503);
        assertThat(info.body()).contains(MaintenanceModeFixture.MAINTENANCE_CODE);
    }

    // ===== 補助 =====

    /** 実 TCP のハンドシェイクの HTTP ステータス（成功は 101）。 */
    private int handshake(String path) {
        try {
            WebSocket socket = http.newWebSocketBuilder().buildAsync(
                    URI.create("ws://localhost:" + port + path), new WebSocket.Listener() { }).join();
            socket.abort();
            return 101;
        } catch (CompletionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException refused) {
                return refused.getResponse().statusCode();
            }
            throw e;
        }
    }

    private StompSession connect(long userId) throws Exception {
        StompHeaders headers = new StompHeaders();
        headers.add("Authorization", "Bearer " + tokens.issueAccessToken(userId, List.of("USER")));
        StompSession session = stomp.connectAsync("ws://localhost:" + port + "/ws/websocket", new WebSocketHttpHeaders(),
                headers, new StompSessionHandlerAdapter() { }).get(10, TimeUnit.SECONDS);
        sessions.add(session);
        return session;
    }

    private void sendChat(StompSession sender, String body) {
        sender.send("/app/chat.send", Map.of("channelId", channelId, "body", body));
    }

    private List<String> savedBodies() {
        return jdbc.queryForList("SELECT body FROM chat_messages WHERE channel_id = ? ORDER BY id",
                String.class, channelId);
    }

    private String topic() {
        return "/topic/channels/" + channelId;
    }

    private void publishToChannel(String marker) {
        messaging.convertAndSend(topic(), Map.of("type", "PROBE", "text", marker));
    }

    private boolean canaryArrives(Inbox errors) {
        messaging.convertAndSendToUser(String.valueOf(senderId), ERROR_QUEUE, Map.of("text", "CANARY"));
        return errors.contains("CANARY");
    }

    /** 購読が成立する（サーバーからの配信が届く）まで待つ。 */
    private static Inbox subscribeReady(StompSession session, String destination, Consumer<String> publish) {
        Inbox inbox = new Inbox();
        session.subscribe(destination, inbox);
        await().atMost(WAIT).pollInterval(Duration.ofMillis(200)).until(() -> {
            publish.accept("CANARY");
            return inbox.contains("CANARY");
        });
        return inbox;
    }

    private void awaitIdle() {
        for (ThreadPoolTaskExecutor executor : List.of(inbound, outbound)) {
            await().atMost(WAIT).pollInterval(Duration.ofMillis(50)).until(() ->
                    executor.getActiveCount() == 0 && executor.getThreadPoolExecutor().getQueue().isEmpty());
        }
    }

    private long createUser() {
        return users.save(UserEntity.builder().email("maintenance-ws-" + UUID.randomUUID() + "@example.com")
                .lastName("試練").firstName("保守").displayName("メンテナンス試練").isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build()).getId();
    }

    private static final class Inbox implements StompFrameHandler {
        private final List<String> texts = new CopyOnWriteArrayList<>();

        @Override
        @NonNull
        public Type getPayloadType(@NonNull StompHeaders headers) {
            return Object.class;
        }

        @Override
        public void handleFrame(@NonNull StompHeaders headers, Object payload) {
            String body = payload instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8)
                    : String.valueOf(payload);
            texts.add(headers + " " + body);
        }

        boolean contains(String marker) {
            return texts.stream().anyMatch(text -> text.contains(marker));
        }
    }
}
