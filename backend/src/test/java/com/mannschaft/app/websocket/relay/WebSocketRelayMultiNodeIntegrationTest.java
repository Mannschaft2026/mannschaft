package com.mannschaft.app.websocket.relay;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.MannschaftApplication;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.entity.SignageScreenEntity;
import com.mannschaft.app.signage.repository.SignageAccessTokenRepository;
import com.mannschaft.app.signage.repository.SignageScreenRepository;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.websocket.TestStompRevocationDelayHook;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.Transport;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * §7.1.2 2 コンテキスト @SpringBootTest — 実 STOMP スタックでのマルチノード relay 到達を検証する
 * （AC-1 実到達 / AC-2 ユーザー宛・非漏洩 / AC-7 サイネージ）。
 *
 * <p>単一 JVM 内で {@code RANDOM_PORT} のフルコンテキストを<b>2 つ</b>起動し、<b>1 個の Valkey Testcontainer を共有</b>する
 * （§7.1.2）。1 つ目はフレームワーク管理（{@code @DynamicPropertySource}）、2 つ目は {@link SpringApplicationBuilder} で
 * <b>明示起動・明示 close</b>し TestContext キャッシュに残さない。{@code @DirtiesContext(AFTER_CLASS)} で後始末する。
 * MySQL は tmpfs 共有（{@code project_testcontainers_mysql_tmpfs_fix}）。nodeId は起動時 UUID のため両コンテキストで自然に異なる（§4.4）。</p>
 *
 * <h3>red 駆動（skeleton は relay Bean 未生成 = ノード間ファンアウトなし）</h3>
 * <ul>
 *   <li><b>AC-1 実到達</b>: ノード B 発 {@code convertAndSend("/topic/...")} をノード A 接続クライアントが受信（relay 無し → 未達 red）。</li>
 *   <li><b>AC-7 サイネージ</b>: {@code /topic/signage/.../update} も同様に跨ノード到達（red）。</li>
 *   <li><b>AC-2 ユーザー宛・非漏洩</b>: ユーザー A を<b>ノード B のみ</b>に接続し、<b>ノード A から</b> A 宛送信 → A（ノード B）に届き、
 *       ノード A 上の別ユーザー C には届かない（relay + Principal 未実装 → 未達 red。両セッションが別ノードであることは別ポート接続で構造的に保証）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.websocket.relay.WebSocketRelayMultiNodeIntegrationTest#isDockerAvailable")
@DisplayName("§7.1.2 2 コンテキスト 実 STOMP マルチノード relay（AC-1 実到達 / AC-2 / AC-7）")
// 環境注記: デフォルト（PER_METHOD）のテストインスタンスライフサイクルでは、静的 @BeforeAll は
// SpringExtension による Node A の ApplicationContext 準備（postProcessTestInstance）より先に実行される。
// そのため startNodeB() 実行時点では Node A の ddl-auto=create によるスキーマ作成が未完了で、
// Node B（ddl-auto=none）がテーブル未作成エラーで起動失敗する。PER_CLASS に変更すると
// テストインスタンス生成・SpringExtension のコンテキスト準備が @BeforeAll より先に走るため、
// Node A のスキーマ作成完了後に Node B が起動する順序を保証できる。
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebSocketRelayMultiNodeIntegrationTest {

    // 環境注記: Wait.forListeningPort() は docker exec 経由の内部ポート確認を伴うが、
    // 開発機の Docker TCP プロキシ環境では exec のストリームハイジャックが正しく中継されず
    // ContainerLaunchException（内部チェックのみタイムアウト）が発生する（外部からの TCP 到達性は問題ない）。
    // ログメッセージ待機（docker logs 経由・exec 不要）に切り替えて回避する（CI の素の Docker でも問題なく動作）。
    @SuppressWarnings("resource")
    static final GenericContainer<?> VALKEY = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections tcp.*\\n", 1)
                    .withStartupTimeout(Duration.ofSeconds(120)));

    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_test")
            .withUsername("test")
            .withPassword("test")
            .withReuse(false)
            .withTmpFs(Map.of("/var/lib/mysql", "rw"));

    static {
        if (isDockerAvailable()) {
            VALKEY.start();
            MYSQL.start();
        }
    }

    /** 2 つ目のノード（明示起動・明示 close）。 */
    private static ConfigurableApplicationContext nodeBContext;
    private static int nodeBPort;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        // ノード A（フレームワーク管理）: 共有 Valkey + 共有 MySQL + relay ON
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", VALKEY::getHost);
        registry.add("spring.data.redis.port", () -> VALKEY.getFirstMappedPort());
        registry.add("mannschaft.websocket.relay.enabled", () -> "true");
    }

    @LocalServerPort
    int nodeAPort;

    @Autowired
    SimpMessagingTemplate templateA;

    @Autowired
    AuthTokenService authTokenService;

    @Autowired SignageScreenRepository signageScreens;
    @Autowired SignageAccessTokenRepository signageTokens;
    @Autowired SecretTokenVault tokenVault;
    @Autowired PlatformTransactionManager transactions;
    @Autowired SimpleBrokerMessageHandler broker;
    @PersistenceContext EntityManager em;

    private Long signageScreenId;
    private Long signageTokenId;
    private Long signageTeamId;
    private static final long SIGNAGE_ACTOR = 90301L;

    @Autowired ChatChannelRepository chatChannels;
    @Autowired ChatChannelMemberRepository chatMembers;

    /** AC-1 の使い捨てチャネルのメンバー（seed と衝突しない値）。 */
    private static final long BROADCAST_MEMBER = 90401L;

    private Long broadcastChannelId;

    private final List<WebSocketStompClient> clients = new ArrayList<>();

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    static void startNodeB() {
        if (!isDockerAvailable()) {
            return;
        }
        // 2 つ目のコンテキストを明示起動（同一 Valkey / 同一 MySQL・スキーマはノード A が作成済みのため ddl-auto=none）
        // 環境注記: SpringApplicationBuilder#properties(...) は最低優先度（defaultProperties）で登録されるため、
        // application.yml の明示的な server.port: 8080 に上書きされ PortInUseException になる。
        // コマンドライン引数（--server.port=0 等）は Spring Boot の設定ソース優先順位が最も高く、
        // application.yml の値を確実に上書きできるため run(String...) 引数として渡す。
        nodeBContext = new SpringApplicationBuilder(MannschaftApplication.class)
                .profiles("test")
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                        "--spring.datasource.username=" + MYSQL.getUsername(),
                        "--spring.datasource.password=" + MYSQL.getPassword(),
                        "--spring.jpa.hibernate.ddl-auto=none",
                        "--spring.data.redis.host=" + VALKEY.getHost(),
                        "--spring.data.redis.port=" + VALKEY.getFirstMappedPort(),
                        "--mannschaft.websocket.relay.enabled=true");
        nodeBPort = Integer.parseInt(nodeBContext.getEnvironment().getProperty("local.server.port", "0"));
    }

    @AfterAll
    static void stopNodeB() {
        if (nodeBContext != null) {
            nodeBContext.close();
        }
    }

    @AfterEach
    void stopClients() {
        List<RuntimeException> cleanupFailures = new ArrayList<>();
        for (WebSocketStompClient c : clients) {
            try { c.stop(); } catch (RuntimeException failure) { cleanupFailures.add(failure); }
        }
        clients.clear();
        if (broadcastChannelId != null) {
            try {
                chatMembers.findAll().stream().filter(m -> broadcastChannelId.equals(m.getChannelId()))
                        .forEach(chatMembers::delete);
                chatChannels.deleteById(broadcastChannelId);
            } catch (RuntimeException failure) { cleanupFailures.add(failure); }
            broadcastChannelId = null;
        }
        if (signageTeamId != null) {
            try {
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    if (signageTokenId != null) em.createQuery("delete from SignageAccessTokenEntity where id = :id")
                            .setParameter("id", signageTokenId).executeUpdate();
                    if (signageScreenId != null) em.createQuery("delete from SignageScreenEntity where id = :id")
                            .setParameter("id", signageScreenId).executeUpdate();
                    em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", signageTeamId).executeUpdate();
                    em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", SIGNAGE_ACTOR).executeUpdate();
                });
            } catch (RuntimeException failure) { cleanupFailures.add(failure); }
            signageTokenId = null;
            signageScreenId = null;
            signageTeamId = null;
        }
        assertThat(cleanupFailures).as("全clientを停止してから所有Signage fixtureを回収する").isEmpty();
    }

    @Test
    @DisplayName("前提: 2 コンテキストが別ポート（別ノード）で起動していること（AC-2 の偽陰性防止）")
    void twoNodesAreDistinct() {
        assertThat(nodeBPort).isPositive();
        assertThat(nodeBPort)
                .as("ノード A とノード B が別ポート＝別ノードであること（同一ノードだと relay を通らず偽陰性の緑になる・§7.4.2）")
                .isNotEqualTo(nodeAPort);
    }

    @Autowired MembershipService membershipService;

    /**
     * CMP-261124-0159 PR-WS（AC-0159-95）: ノード A で除名をコミットした後、ノード B に購読中の除名された MEMBER へは、
     * どちらのノード発の配信も届かない。ノード B の既存購読の再認可（Valkey の失効通知）を欠落させても、送出ガードが
     * Valkey の世代番号を照合して旧許可を使わない。残る MEMBER は両ノード発を全件受信する。
     */
    @Test
    @DisplayName("V-0159-95-1: ノード A で除名をコミットした時刻以後、ノード B の除名された MEMBER へ MESSAGE が 0 件（失効通知の欠落でも）。残る MEMBER は全件受信")
    void 他ノードでの除名の直後から届かない() throws Exception {
        long stays = 90_601L;
        long removed = 90_602L;
        Long[] team = new Long[1];
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, stays);
            MembershipTestHelper.insertActiveUser(em, removed);
            team[0] = TeamOrgFixtureHelper.insertTeam(em, "PR-WS二ノード", "prws-2n-" + UUID.randomUUID().toString().substring(0, 20));
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", team[0]).executeUpdate();
            MembershipTestHelper.insertMembership(em, stays, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, removed, ScopeType.TEAM, team[0], RoleKind.MEMBER);
        });
        ChatChannelEntity channel = chatChannels.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PRIVATE).teamId(team[0])
                .name("prws-2n-" + UUID.randomUUID()).isPrivate(true).createdBy(stays).build());
        broadcastChannelId = channel.getId();
        for (long user : new long[] {stays, removed}) {
            chatMembers.save(ChatChannelMemberEntity.builder()
                    .channelId(broadcastChannelId).userId(user).role(ChannelMemberRole.MEMBER).build());
        }
        String destination = "/topic/channels/" + broadcastChannelId;
        TestStompRevocationDelayHook hookB = nodeBContext.getBean(TestStompRevocationDelayHook.class);
        SimpleBrokerMessageHandler brokerB = nodeBContext.getBean(SimpleBrokerMessageHandler.class);
        SimpMessagingTemplate templateB = nodeBContext.getBean(SimpMessagingTemplate.class);
        hookB.skip(true);
        try {
            BlockingQueue<Object> staysInbox = new LinkedBlockingQueue<>();
            BlockingQueue<Object> removedInbox = new LinkedBlockingQueue<>();
            subscribeOn(brokerB, connect(nodeBPort, authTokenService.issueAccessToken(stays, List.of("USER"))),
                    destination, staysInbox);
            subscribeOn(brokerB, connect(nodeBPort, authTokenService.issueAccessToken(removed, List.of("USER"))),
                    destination, removedInbox);
            templateB.convertAndSend(destination, Map.of("type", "WARM_UP"));
            assertThat(staysInbox.poll(10, TimeUnit.SECONDS)).as("前提: 購読が成立している").isNotNull();
            assertThat(removedInbox.poll(10, TimeUnit.SECONDS)).as("前提: 除名の前は受信する").isNotNull();

            membershipService.leaveByUserAndScope(removed, ScopeType.TEAM, team[0], LeaveReason.REMOVED, null);
            for (int i = 0; i < 3; i++) {
                templateA.convertAndSend(destination, Map.of("type", "MESSAGE_CREATED", "node", "A", "seq", i));
                templateB.convertAndSend(destination, Map.of("type", "MESSAGE_CREATED", "node", "B", "seq", i));
            }

            int received = 0;
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (received < 6 && System.nanoTime() < deadline) {
                if (staysInbox.poll(100, TimeUnit.MILLISECONDS) != null) {
                    received++;
                }
            }
            assertThat(received).as("残る MEMBER は両ノード発を全件受信").isEqualTo(6);
            Thread.sleep(2_000);
            assertThat(removedInbox).as("除名された MEMBER へはノード B でも 0 件（失効通知の欠落でも世代照合で止まる）").isEmpty();
        } finally {
            hookB.reset();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:a, :b)")
                        .setParameter("a", stays).setParameter("b", removed).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", team[0]).executeUpdate();
            });
        }
    }

    @Autowired com.mannschaft.app.websocket.access.StompAccessGenerationStore accessGenerationStore;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    /**
     * CMP-261124-0159 PR-WS（AC-0159-95）: Valkey の失効処理中の印は TTL を付けずに持ち（{@code volatile-*} で印だけが
     * 退避されない）、印を足すと世代も上がる。2 つの処理が重なっても、先の確定で後の印は消えない。
     */
    @Test
    @DisplayName("V-0159-95-12: Valkey の失効処理中の印は TTL を持たず、印を足すと世代も上がり、重なった処理は自分の印だけを外す")
    void Valkeyの印は退避されず世代も上がる() {
        String key = "TEAM:" + (990_000_000L + System.nanoTime() % 1_000_000L);
        String genKey = "mannschaft:ws:access-gen:" + key;
        // 既存の世代を用意する（印を足す前の世代）
        accessGenerationStore.bump(java.util.Set.of(key));
        String before = stringRedisTemplate.opsForValue().get(genKey);
        assertThat(before).isNotNull();
        assertThat(accessGenerationStore.current(List.of(key)).get(0)).isEqualTo(before);

        accessGenerationStore.beginPending(java.util.Set.of(key), "first");
        String afterBegin = stringRedisTemplate.opsForValue().get(genKey);
        assertThat(afterBegin).as("印を足した直後（取り外す前）に Valkey の世代の値が変わっている").isNotEqualTo(before);
        accessGenerationStore.beginPending(java.util.Set.of(key), "second");

        Long ttl = stringRedisTemplate.getExpire("mannschaft:ws:access-pending:" + key);
        assertThat(ttl).as("印のキーに TTL を付けない（-1）").isEqualTo(-1L);
        assertThat(stringRedisTemplate.getExpire("mannschaft:ws:access-gen:" + key)).isEqualTo(-1L);
        assertThat(accessGenerationStore.current(List.of(key)).get(0)).isEqualTo("PENDING:2");

        accessGenerationStore.endPending(java.util.Set.of(key), "first");
        assertThat(accessGenerationStore.current(List.of(key)).get(0)).as("後の処理の印は残る").isEqualTo("PENDING:1");

        accessGenerationStore.endPending(java.util.Set.of(key), "second");
        String after = accessGenerationStore.current(List.of(key)).get(0);
        assertThat(after).doesNotStartWith("PENDING:").isNotEqualTo(before);
    }

    @Test
    @DisplayName("V-0159-95-16: 後続の失効処理が来ないキーに残った期限切れの印を、定期の回収が取り除く（有効な印は残す）")
    void 期限切れの印を回収する() {
        String key = "TEAM:" + (991_000_000L + System.nanoTime() % 1_000_000L);
        String pendingKey = "mannschaft:ws:access-pending:" + key;
        stringRedisTemplate.opsForZSet().add(pendingKey, "expired", 1.0);
        accessGenerationStore.beginPending(java.util.Set.of(key), "alive");
        // beginPending は自分のキーの期限切れも掃除するので、期限切れの印を改めて置く（後続の処理が来ない状態）
        stringRedisTemplate.opsForZSet().add(pendingKey, "expired-later", 1.0);

        new com.mannschaft.app.websocket.access.StompAccessPendingSweeper(
                (com.mannschaft.app.websocket.access.ValkeyStompAccessGenerationStore) accessGenerationStore).sweep();

        assertThat(stringRedisTemplate.opsForZSet().range(pendingKey, 0, -1)).containsExactly("alive");
        accessGenerationStore.endPending(java.util.Set.of(key), "alive");
    }

    /** 購読し、指定ノードのブローカーの購読表に載るまで待つ。 */
    private void subscribeOn(SimpleBrokerMessageHandler nodeBroker, StompSession session, String destination,
                             BlockingQueue<Object> inbox) {
        String subscriptionId = UUID.randomUUID().toString();
        StompHeaders headers = new StompHeaders();
        headers.setId(subscriptionId);
        headers.setDestination(destination);
        session.subscribe(headers, frameHandler(inbox));
        var probe = MessageBuilder.withPayload(new byte[0])
                .setHeader(SimpMessageHeaderAccessor.MESSAGE_TYPE_HEADER, SimpMessageType.MESSAGE)
                .setHeader(SimpMessageHeaderAccessor.DESTINATION_HEADER, destination).build();
        await().atMost(Duration.ofSeconds(10)).until(() -> nodeBroker.getSubscriptionRegistry().findSubscriptions(probe)
                .values().stream().anyMatch(ids -> ids.contains(subscriptionId)));
    }

    @Test
    @DisplayName("AC-1: ノード B 発の /topic ブロードキャストがノード A 接続クライアントに到達する（relay 無し → red）")
    void broadcast_crossNode_reaches() throws Exception {
        BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        // AC-1 は「/topic ブロードキャストが relay で跨ノード到達する」ことの検証。Publisher/Subscriber は /topic 始まりを
        // 一律 BROADCAST 中継するため（§4.2.1(i)）、宛先の種類によらず relay 経路の到達性は同値に検証できる。
        // 宛先は、先行リリースの範囲内で必ず残る実在のブロードキャスト（チャットチャネル本文）とし、
        // 購読認可（§2.6）を満たすよう使い捨てチャネルのメンバーとして購読する。
        // 注記: 従来の中立トピック（/topic/relay-broadcast-test）は宛先ポリシー（§2.7）の許可リスト外で購読できず、
        // 一時期使ったコルクボードは範囲外機能として閉鎖され得るため使わない。
        ChatChannelEntity channel = chatChannels.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PRIVATE).teamId(990_911L)
                .name("relay-broadcast-" + UUID.randomUUID()).isPrivate(true).createdBy(BROADCAST_MEMBER).build());
        broadcastChannelId = channel.getId();
        chatMembers.save(ChatChannelMemberEntity.builder()
                .channelId(broadcastChannelId).userId(BROADCAST_MEMBER).role(ChannelMemberRole.MEMBER).build());
        String broadcastDestination = "/topic/channels/" + broadcastChannelId;
        StompSession sessionA = connect(nodeAPort, authTokenService.issueAccessToken(BROADCAST_MEMBER, List.of("USER")));
        String subscriptionId = UUID.randomUUID().toString();
        StompHeaders subscriptionHeaders = new StompHeaders();
        subscriptionHeaders.setId(subscriptionId);
        subscriptionHeaders.setDestination(broadcastDestination);
        sessionA.subscribe(subscriptionHeaders, frameHandler(inbox));
        var registered = MessageBuilder.withPayload(new byte[0])
                .setHeader(SimpMessageHeaderAccessor.MESSAGE_TYPE_HEADER, SimpMessageType.MESSAGE)
                .setHeader(SimpMessageHeaderAccessor.DESTINATION_HEADER, broadcastDestination).build();
        await().atMost(Duration.ofSeconds(10)).until(() -> broker.getSubscriptionRegistry().findSubscriptions(registered)
                .values().stream().anyMatch(ids -> ids.contains(subscriptionId)));

        // ノード B（別コンテキスト）から配信
        SimpMessagingTemplate templateB = nodeBContext.getBean(SimpMessagingTemplate.class);
        templateB.convertAndSend(broadcastDestination, Map.of("type", "MESSAGE_CREATED", "text", "跨ノード"));

        assertThat(inbox.poll(4, TimeUnit.SECONDS))
                .as("ノード B 発のブロードキャストがノード A のクライアントに届くこと（relay 実装後に成立）")
                .isNotNull();
    }

    @Test
    @DisplayName("AC-7: ノード B 発の /topic/signage/.../update がノード A 接続クライアントに到達する（red）")
    void signageBroadcast_crossNode_reaches() throws Exception {
        var capability = tokenVault.issueBase64Url();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, SIGNAGE_ACTOR);
            signageTeamId = TeamOrgFixtureHelper.insertTeam(em, "relay掲示専用", "relay-" + UUID.randomUUID().toString().substring(0, 24));
            var screen = signageScreens.saveAndFlush(SignageScreenEntity.builder().scopeType("TEAM")
                    .scopeId(signageTeamId).name("relay掲示専用").createdBy(SIGNAGE_ACTOR).build());
            signageScreenId = screen.getId();
            var token = signageTokens.saveAndFlush(SignageAccessTokenEntity.builder().screenId(signageScreenId)
                    .name("relay専用資格").tokenHash(capability.hash()).createdBy(SIGNAGE_ACTOR).build());
            signageTokenId = token.getId();
        });
        // 両ノードのRepositoryが同じ永続資格を参照することを、実際の独立DB照合で確かめる。
        assertThat(nodeBContext.getBean(SignageAccessTokenRepository.class)
                .findSocketAccessById(signageTokenId, signageScreenId)).isPresent();
        BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        StompSession sessionA = connect(nodeAPort, null, capability.plaintext());
        String destination = "/topic/signage/" + signageScreenId + "/update";
        String subscriptionId = UUID.randomUUID().toString();
        StompHeaders subscriptionHeaders = new StompHeaders();
        subscriptionHeaders.setId(subscriptionId);
        subscriptionHeaders.setDestination(destination);
        sessionA.subscribe(subscriptionHeaders, frameHandler(inbox));
        var message = MessageBuilder.withPayload(new byte[0])
                .setHeader(SimpMessageHeaderAccessor.MESSAGE_TYPE_HEADER, SimpMessageType.MESSAGE)
                .setHeader(SimpMessageHeaderAccessor.DESTINATION_HEADER, destination).build();
        await().atMost(Duration.ofSeconds(10)).until(() -> broker.getSubscriptionRegistry().findSubscriptions(message)
                .values().stream().anyMatch(ids -> ids.contains(subscriptionId)));

        SimpMessagingTemplate templateB = nodeBContext.getBean(SimpMessagingTemplate.class);
        templateB.convertAndSend(destination, Map.of("type", "SLIDE_UPDATE"));

        assertThat(inbox.poll(4, TimeUnit.SECONDS))
                .as("サイネージ topic も単一ブローカーマージにより relay 対象となり跨ノード到達すること（§2.1 / AC-7）")
                .isNotNull();
    }

    @Test
    @DisplayName("AC-2: ユーザー宛がノードを跨いで到達し、他ユーザーには漏洩しない（relay + Principal 未実装 → red）")
    void userDestination_crossNode_reachesTarget_notLeakToOthers() throws Exception {
        long userA = 90101L;
        long userC = 90102L;

        // ユーザー A は「ノード B のみ」に接続する
        BlockingQueue<Object> inboxA = new LinkedBlockingQueue<>();
        StompSession sessionA = connect(nodeBPort, authTokenService.issueAccessToken(userA, List.of("USER")));
        sessionA.subscribe("/user/queue/notifications", frameHandler(inboxA));

        // ユーザー C は「ノード A」に接続する（漏洩監視）
        BlockingQueue<Object> inboxC = new LinkedBlockingQueue<>();
        StompSession sessionC = connect(nodeAPort, authTokenService.issueAccessToken(userC, List.of("USER")));
        sessionC.subscribe("/user/queue/notifications", frameHandler(inboxC));
        Thread.sleep(300);

        // ノード A から A 宛に送信（A はノード A に居ないため relay 必須）
        templateA.convertAndSendToUser(String.valueOf(userA), "/queue/notifications",
                Map.of("type", "TEST", "message", "A 宛"));

        assertThat(inboxA.poll(4, TimeUnit.SECONDS))
                .as("ユーザー A（ノード B 接続）に、ノード A 発のユーザー宛通知が到達すること（relay + Principal 実装後に成立）")
                .isNotNull();
        assertThat(inboxC.poll(1, TimeUnit.SECONDS))
                .as("別ユーザー C には漏洩しないこと")
                .isNull();
    }

    // ───────────────────────── ヘルパ ─────────────────────────

    private StompFrameHandler frameHandler(BlockingQueue<Object> inbox) {
        return new StompFrameHandler() {
            @Override
            public @NonNull Type getPayloadType(@NonNull StompHeaders headers) {
                return Object.class;
            }

            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                inbox.offer(payload);
            }
        };
    }

    private StompSession connect(int port, String jwtOrNull) throws Exception {
        return connect(port, jwtOrNull, null);
    }

    private StompSession connect(int port, String jwtOrNull, String signageToken) throws Exception {
        List<Transport> transports = List.of(new WebSocketTransport(new StandardWebSocketClient()));
        WebSocketStompClient client = new WebSocketStompClient(new SockJsClient(transports));
        client.setMessageConverter(new MappingJackson2MessageConverter());
        clients.add(client);

        WebSocketHttpHeaders handshakeHeaders = new WebSocketHttpHeaders();
        handshakeHeaders.add("Origin", "http://localhost:8080");

        StompHeaders connectHeaders = new StompHeaders();
        if (jwtOrNull != null) {
            connectHeaders.add("Authorization", "Bearer " + jwtOrNull);
        }
        if (signageToken != null) {
            connectHeaders.setPasscode(signageToken);
        }

        String url = "http://localhost:" + port + "/ws";
        return client.connectAsync(url, handshakeHeaders, connectHeaders, new StompSessionHandlerAdapter() { })
                .get(5, TimeUnit.SECONDS);
    }
}
