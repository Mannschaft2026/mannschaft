package com.mannschaft.app.websocket;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import com.mannschaft.app.corkboard.repository.CorkboardRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.village.entity.VillageEntity;
import com.mannschaft.app.village.entity.VillageMembershipEntity;
import com.mannschaft.app.village.entity.enums.VillageBulletinVisibility;
import com.mannschaft.app.village.entity.enums.VillageJoinPolicy;
import com.mannschaft.app.village.entity.enums.VillageRole;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.entity.enums.VillageType;
import com.mannschaft.app.village.entity.enums.VillageVisibility;
import com.mannschaft.app.village.repository.VillageMembershipRepository;
import com.mannschaft.app.village.repository.VillageRepository;
import com.mannschaft.app.village.service.VillageLobbyPresenceService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.ConnectionLostException;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * 範囲外機能の STOMP 閉鎖（陣 A2）の実接続試験。受け入れ条件 AC6〜AC9（AC10 の一部の対照を含む）。
 *
 * <p>実 STOMP スタック（RANDOM_PORT・実 Security・実 inbound/outbound インターセプタ・実
 * {@code StompErrorCodeErrorHandler}）に実 STOMP クライアントで接続し、クライアントが受け取る
 * ERROR フレームの {@code x-error-code} と、配信の到達／不到達を確かめる。作法は
 * {@link WebSocketStompRejectionIntegrationTest} に揃える。</p>
 *
 * <ul>
 *   <li>AC6: 閉鎖 OFF で範囲外 5 系統（corkboard・match live・緊急休業確認・signage・村ロビー在席）への SUBSCRIBE は、
 *       権限あり（チーム ADMIN・村メンバー）／権限なし（非所属）／他テナント（別チーム ADMIN）の誰でも
 *       {@code FEATURE_DISABLED}。業務側の FORBIDDEN／UNAUTHENTICATED より先に閉鎖が効く。</li>
 *   <li>AC7: 閉鎖 OFF で {@code /app/villages/{id}/lobby/presence/join} の SEND は {@code FEATURE_DISABLED}、
 *       在席サービスは呼ばれない（Valkey に在席キーを書かない）。対照: 閉鎖 ON では書く。</li>
 *   <li>AC8: 閉鎖 OFF でも範囲内 {@code /topic/channels/{id}}・{@code /user/queue/notifications} は購読・配信とも従来どおり。</li>
 *   <li>AC9: 閉鎖 ON で成立していた範囲外の購読に、閉鎖 OFF へ切り替えた後の配信は届かない（範囲内には届く）。</li>
 * </ul>
 *
 * <p>閉鎖 OFF は {@link ExtendedScopeClosed} 札（全体リスナーが各テスト前に is_enabled=0 を upsert）。
 * 構成キーを増やさないため {@code @MockitoBean}・入れ子 {@code @TestConfiguration} は置かない
 * （{@code ChatChannelSubscriptionAuthzIntegrationTest} と同じ構成キー）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("範囲外機能の STOMP 閉鎖（陣 A2）実接続試験")
class ExtendedScopeStompClosureIT extends AbstractMySqlIntegrationTest {

    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;
    private static final String FEATURE_DISABLED = StompErrorCode.FEATURE_DISABLED.name();

    private static final long SCOPE_ADMIN = 926_120_601L;
    private static final long OUTSIDER = 926_120_602L;
    private static final long OTHER_TENANT_ADMIN = 926_120_603L;

    private static Fixture fixture;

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
    private CorkboardRepository corkboardRepository;
    @Autowired
    private VillageRepository villageRepository;
    @Autowired
    private VillageMembershipRepository villageMembershipRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    private final List<WebSocketStompClient> clients = new ArrayList<>();
    private final List<Connection> connections = new ArrayList<>();

    @BeforeEach
    void ensureFixture() {
        if (fixture == null) {
            fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
        }
    }

    @AfterEach
    void tearDown() {
        for (Connection connection : connections) {
            CompletableFuture<StompSession> future = connection.session();
            if (!future.isDone() || future.isCompletedExceptionally()) {
                continue;
            }
            StompSession session = future.join();
            if (session.isConnected() && !connection.handler().error.isDone()) {
                session.disconnect();
            }
        }
        connections.clear();
        clients.forEach(WebSocketStompClient::stop);
        clients.clear();
    }

    // =====================================================================
    // AC6: 範囲外 5 系統の SUBSCRIBE は誰でも FEATURE_DISABLED
    // =====================================================================

    enum Persona { SCOPE_ADMIN, OUTSIDER, OTHER_TENANT_ADMIN }

    enum OutOfScopeTopic { CORKBOARD, MATCH_LIVE, EMERGENCY_CLOSURE, SIGNAGE, VILLAGE_LOBBY }

    static Stream<Arguments> topicsTimesPersonas() {
        return Stream.of(OutOfScopeTopic.values())
                .flatMap(topic -> Stream.of(Persona.values()).map(persona -> Arguments.of(topic, persona)));
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("topicsTimesPersonas")
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖OFF: 範囲外5系統の SUBSCRIBE は権限あり/なし/他テナントの誰でも FEATURE_DISABLED・購読不成立")
    void 閉鎖OFFで範囲外の購読はFEATURE_DISABLED(OutOfScopeTopic topic, Persona persona) throws Exception {
        Connection connection = open(userIdOf(persona));
        StompSession session = connection.await();

        session.subscribe(destinationOf(topic), new StompSessionHandlerAdapter() { });
        StompHeaders error = connection.awaitError();

        assertThat(error.getFirst(StompErrorCode.HEADER))
                .as("%s を %s が購読 → 業務側の FORBIDDEN 等より先に閉鎖で拒否", destinationOf(topic), persona)
                .isEqualTo(FEATURE_DISABLED);
        assertThat(connection.awaitClosed()).as("ERROR の後にサーバが接続を閉じる（購読は成立しない）").isNotNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖OFF: /ws/signage 端点からの signage 購読も FEATURE_DISABLED（端点によらず同じチャンネルを通る）")
    void 閉鎖OFFでws_signage端点のsignage購読もFEATURE_DISABLED() throws Exception {
        Connection connection = openSignageEndpoint(SCOPE_ADMIN);

        connection.await().subscribe(destinationOf(OutOfScopeTopic.SIGNAGE), new StompSessionHandlerAdapter() { });

        assertThat(connection.awaitError().getFirst(StompErrorCode.HEADER)).isEqualTo(FEATURE_DISABLED);
        assertThat(connection.awaitClosed()).as("ERROR の後にサーバが接続を閉じる").isNotNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖OFF: 匿名接続の corkboard 購読（購読認可が無い宛先）も FEATURE_DISABLED")
    void 閉鎖OFFで匿名のcorkboard購読もFEATURE_DISABLED() throws Exception {
        Connection connection = openAnonymous();
        connection.await().subscribe(destinationOf(OutOfScopeTopic.CORKBOARD), new StompSessionHandlerAdapter() { });

        assertThat(connection.awaitError().getFirst(StompErrorCode.HEADER)).isEqualTo(FEATURE_DISABLED);
    }

    @Test
    @DisplayName("(AC6/AC10 対照) 閉鎖ON: 権限ある ADMIN の緊急休業確認購読と corkboard 購読は成立し、配信が届く")
    void 閉鎖ONなら権限ある購読は成立する() throws Exception {
        StompSession session = open(SCOPE_ADMIN).await();
        BlockingQueue<Object> closures = new LinkedBlockingQueue<>();
        BlockingQueue<Object> corkboard = new LinkedBlockingQueue<>();
        session.subscribe(destinationOf(OutOfScopeTopic.EMERGENCY_CLOSURE), collecting(closures));
        session.subscribe(destinationOf(OutOfScopeTopic.CORKBOARD), collecting(corkboard));

        assertThat(sendUntilReceived(destinationOf(OutOfScopeTopic.EMERGENCY_CLOSURE), closures))
                .as("権限ある ADMIN の緊急休業確認購読に配信が届く（AC6 の『権限あり』が本当に権限ありである対照）")
                .isNotNull();
        assertThat(sendUntilReceived(destinationOf(OutOfScopeTopic.CORKBOARD), corkboard))
                .as("閉鎖ONの corkboard 購読に配信が届く").isNotNull();
    }

    // =====================================================================
    // AC7: 村ロビー在席の SEND は拒否、在席サービスは呼ばれない
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC7) 閉鎖OFF: 村メンバーの /app/villages/{id}/lobby/presence/join SEND は FEATURE_DISABLED・在席キーを書かない")
    void 閉鎖OFFで村ロビーjoinのSENDは拒否される() throws Exception {
        ValueOperations<String, String> ops = stubPresenceStore();
        Connection connection = open(SCOPE_ADMIN);
        StompSession session = connection.await();

        session.send("/app/villages/" + fixture.villageId() + "/lobby/presence/join", Map.of());
        StompHeaders error = connection.awaitError();

        assertThat(error.getFirst(StompErrorCode.HEADER)).isEqualTo(FEATURE_DISABLED);
        verify(ops, never()).set(startsWith(presenceKeyPrefix()), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("(AC7 対照) 閉鎖ON: 村メンバーの join SEND は在席サービスまで届き、在席キーを書く（観測点の検出力）")
    void 閉鎖ONなら村ロビーjoinは在席キーを書く() throws Exception {
        ValueOperations<String, String> ops = stubPresenceStore();
        StompSession session = open(SCOPE_ADMIN).await();

        session.send("/app/villages/" + fixture.villageId() + "/lobby/presence/join", Map.of());

        verify(ops, timeout(20_000)).set(startsWith(presenceKeyPrefix()), anyString(), anyLong(), any());
    }

    // =====================================================================
    // AC8: 範囲内は従来どおり
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC8) 閉鎖OFFでも範囲内 /topic/channels/{id} と /user/queue/notifications は購読・配信とも従来どおり")
    void 閉鎖OFFでも範囲内の購読と配信は従来どおり() throws Exception {
        Connection connection = open(SCOPE_ADMIN);
        StompSession session = connection.await();
        BlockingQueue<Object> channel = new LinkedBlockingQueue<>();
        BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        session.subscribe("/topic/channels/" + fixture.channelId(), collecting(channel));
        session.subscribe("/user/queue/notifications", collecting(inbox));

        assertThat(sendUntilReceived("/topic/channels/" + fixture.channelId(), channel))
                .as("範囲内チャンネルの配信が届く").isNotNull();
        Object notification = null;
        for (int i = 0; i < 150 && notification == null; i++) {
            messagingTemplate.convertAndSendToUser(String.valueOf(SCOPE_ADMIN), "/queue/notifications",
                    Map.of("n", i));
            notification = inbox.poll(200, TimeUnit.MILLISECONDS);
        }
        assertThat(notification).as("本人宛 /user/queue/notifications の配信が届く").isNotNull();
        assertThat(connection.handler().error.isDone()).as("範囲内の購読で ERROR は来ない").isFalse();
    }

    // =====================================================================
    // AC9: 既存購読があっても OFF 切替後の範囲外配信は届かない
    // =====================================================================

    @Test
    @DisplayName("(AC9) 閉鎖ONで成立した購読でも、OFFへ切り替えた後の範囲外への配信は届かず、範囲内には届く")
    void 切替後は範囲外の既存購読に配信されない() throws Exception {
        StompSession session = open(SCOPE_ADMIN).await();
        BlockingQueue<Object> corkboard = new LinkedBlockingQueue<>();
        BlockingQueue<Object> village = new LinkedBlockingQueue<>();
        BlockingQueue<Object> channel = new LinkedBlockingQueue<>();
        session.subscribe(destinationOf(OutOfScopeTopic.CORKBOARD), collecting(corkboard));
        session.subscribe(destinationOf(OutOfScopeTopic.VILLAGE_LOBBY), collecting(village));
        session.subscribe("/topic/channels/" + fixture.channelId(), collecting(channel));
        assertThat(sendUntilReceived(destinationOf(OutOfScopeTopic.CORKBOARD), corkboard))
                .as("前提: 閉鎖ONでは corkboard の購読が成立して配信が届く").isNotNull();
        assertThat(sendUntilReceived(destinationOf(OutOfScopeTopic.VILLAGE_LOBBY), village))
                .as("前提: 閉鎖ONでは村ロビー在席の購読が成立して配信が届く").isNotNull();
        assertThat(sendUntilReceived("/topic/channels/" + fixture.channelId(), channel))
                .as("前提: 範囲内チャンネルにも届く").isNotNull();
        corkboard.clear();
        village.clear();
        channel.clear();

        switchClosure(false);
        messagingTemplate.convertAndSend(destinationOf(OutOfScopeTopic.CORKBOARD), Map.of("after", "off"));
        messagingTemplate.convertAndSend(destinationOf(OutOfScopeTopic.VILLAGE_LOBBY), Map.of("after", "off"));
        messagingTemplate.convertAndSend("/topic/channels/" + fixture.channelId(), Map.of("after", "off"));

        assertThat(channel.poll(20, TimeUnit.SECONDS)).as("範囲内チャンネルには切替後も届く").isNotNull();
        // 範囲外の 2 件は範囲内の 1 件より先に送っている。範囲内が届いた後さらに待っても来ないことを確かめる。
        assertThat(corkboard.poll(2, TimeUnit.SECONDS)).as("閉鎖OFF後の corkboard 配信は届かない").isNull();
        assertThat(village.poll(1, TimeUnit.SECONDS)).as("閉鎖OFF後の村ロビー在席配信は届かない").isNull();
    }

    // =====================================================================
    // 補助
    // =====================================================================

    private record Fixture(Long teamId, Long otherTeamId, Long channelId, UUID villageId, UUID matchId, Long boardId) {
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A2閉鎖 対象チーム", "a2-stomp-team-" + suffix);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "A2閉鎖 他テナント", "a2-stomp-other-" + suffix);
        for (long id : new long[]{SCOPE_ADMIN, OUTSIDER, OTHER_TENANT_ADMIN}) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        MembershipTestHelper.insertMembership(em, SCOPE_ADMIN, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, SCOPE_ADMIN, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, OTHER_TENANT_ADMIN, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, OTHER_TENANT_ADMIN, "ADMIN", otherTeamId, null);

        ChatChannelEntity channel = chatChannelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PRIVATE)
                .teamId(teamId)
                .name("A2-" + suffix)
                .isPrivate(true)
                .createdBy(SCOPE_ADMIN)
                .build());
        chatChannelMemberRepository.save(ChatChannelMemberEntity.builder()
                .channelId(channel.getId())
                .userId(SCOPE_ADMIN)
                .role(ChannelMemberRole.MEMBER)
                .build());

        VillageEntity village = villageRepository.save(VillageEntity.builder().slug("a2-stomp-" + suffix)
                .name("A2閉鎖の村").type(VillageType.COMMUNITY).joinPolicy(VillageJoinPolicy.FREE)
                .visibility(VillageVisibility.PUBLIC)
                .bulletinVisibility(VillageBulletinVisibility.MEMBERS_ONLY).build());
        villageMembershipRepository.save(VillageMembershipEntity.builder().villageId(village.getId())
                .subjectType(VillageSubjectType.USER).subjectId(SCOPE_ADMIN).role(VillageRole.VILLAGER)
                .joinedAt(LocalDateTime.now()).build());
        // CMP-261124-0159 PR-WS: コルクボードにも購読認可が付いたため、権限ある ADMIN が閲覧できる実在のチームのボードを使う
        CorkboardEntity board = corkboardRepository.save(CorkboardEntity.builder()
                .scopeType("TEAM").scopeId(teamId).ownerId(SCOPE_ADMIN).name("A2閉鎖のボード").build());
        return new Fixture(teamId, otherTeamId, channel.getId(), village.getId(), UUID.randomUUID(), board.getId());
    }

    private String destinationOf(OutOfScopeTopic topic) {
        return switch (topic) {
            case CORKBOARD -> "/topic/corkboard/" + fixture.boardId();
            case MATCH_LIVE -> "/topic/matches/" + fixture.matchId() + "/live";
            case EMERGENCY_CLOSURE -> "/topic/teams/" + fixture.teamId() + "/emergency-closures/1/confirmations";
            case SIGNAGE -> "/topic/signage/926120601/update";
            case VILLAGE_LOBBY -> "/topic/villages/" + fixture.villageId() + "/lobby/presence";
        };
    }

    private static long userIdOf(Persona persona) {
        return switch (persona) {
            case SCOPE_ADMIN -> SCOPE_ADMIN;
            case OUTSIDER -> OUTSIDER;
            case OTHER_TENANT_ADMIN -> OTHER_TENANT_ADMIN;
        };
    }

    private String presenceKeyPrefix() {
        return VillageLobbyPresenceService.PRESENCE_KEY_PREFIX + fixture.villageId()
                + VillageLobbyPresenceService.PRESENCE_KEY_SUFFIX;
    }

    /** 基底の StringRedisTemplate モックに、在席サービスが使う値・集合操作のモックを差し込み、値操作を返す。 */
    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> stubPresenceStore() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        given(redisTemplate.opsForValue()).willReturn(ops);
        given(redisTemplate.opsForSet()).willReturn(mock(SetOperations.class));
        return ops;
    }

    private void switchClosure(boolean enabled) {
        FeatureFlagEntity flag = featureFlagRepository.findByFlagKey(CLOSURE_KEY).orElseThrow();
        flag.updateFlag(enabled, null);
        featureFlagRepository.save(flag);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private Object sendUntilReceived(String destination, BlockingQueue<Object> sink) throws InterruptedException {
        Object received = null;
        for (int i = 0; i < 150 && received == null; i++) {
            messagingTemplate.convertAndSend(destination, Map.of("seq", i));
            received = sink.poll(200, TimeUnit.MILLISECONDS);
        }
        return received;
    }

    private static StompFrameHandler collecting(BlockingQueue<Object> sink) {
        return new StompFrameHandler() {
            @Override
            public @NonNull Type getPayloadType(@NonNull StompHeaders headers) {
                return Object.class;
            }

            @Override
            public void handleFrame(@NonNull StompHeaders headers, Object payload) {
                sink.offer(payload != null ? payload : "NULL");
            }
        };
    }

    private static final class ErrorCapturingHandler extends StompSessionHandlerAdapter {
        final CompletableFuture<StompHeaders> error = new CompletableFuture<>();
        final CompletableFuture<Throwable> closed = new CompletableFuture<>();

        @Override
        public void handleFrame(@NonNull StompHeaders headers, Object payload) {
            error.complete(headers);
        }

        @Override
        public void handleTransportError(@NonNull StompSession session, @NonNull Throwable exception) {
            if (exception instanceof ConnectionLostException || error.isDone()) {
                closed.complete(exception);
            }
        }
    }

    private record Connection(CompletableFuture<StompSession> session, ErrorCapturingHandler handler) {
        StompSession await() throws Exception {
            return session.get(60, TimeUnit.SECONDS);
        }

        StompHeaders awaitError() throws Exception {
            return handler.error.get(30, TimeUnit.SECONDS);
        }

        Throwable awaitClosed() throws Exception {
            return handler.closed.get(30, TimeUnit.SECONDS);
        }
    }

    private Connection open(long userId) {
        return connect("/ws/websocket", "Bearer " + authTokenService.issueAccessToken(userId, List.of("USER")));
    }

    /** サイネージ端点 {@code /ws/signage}（SockJS の生 WebSocket 経路）に JWT で接続する。 */
    private Connection openSignageEndpoint(long userId) {
        return connect("/ws/signage/websocket",
                "Bearer " + authTokenService.issueAccessToken(userId, List.of("USER")));
    }

    private Connection openAnonymous() {
        return connect("/ws/websocket", null);
    }

    private Connection connect(String path, String authorization) {
        StandardWebSocketClient raw = new StandardWebSocketClient();
        raw.setUserProperties(Map.<String, Object>of("org.apache.tomcat.websocket.IO_TIMEOUT_MS", "60000"));
        WebSocketStompClient client = new WebSocketStompClient(raw);
        client.setMessageConverter(new MappingJackson2MessageConverter());
        clients.add(client);
        StompHeaders connect = new StompHeaders();
        if (authorization != null) {
            connect.add("Authorization", authorization);
        }
        ErrorCapturingHandler handler = new ErrorCapturingHandler();
        CompletableFuture<StompSession> future = client.connectAsync(
                "ws://localhost:" + port + path, new WebSocketHttpHeaders(), connect, handler);
        Connection connection = new Connection(future, handler);
        connections.add(connection);
        return connection;
    }
}
