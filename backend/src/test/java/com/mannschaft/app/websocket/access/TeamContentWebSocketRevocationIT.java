package com.mannschaft.app.websocket.access;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.service.ChatMemberService;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import com.mannschaft.app.corkboard.repository.CorkboardRepository;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.websocket.TestStompRevocationDelayHook;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.NonNull;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 既存の WebSocket 購読への配信を、受信資格を失った時点で止める（CMP-261124-0159 PR-WS・AC-0159-37・AC-0159-100）。
 *
 * <p>実 STOMP スタック（RANDOM_PORT・実 STOMP クライアント・実 JWT）で、非公開化（{@link TeamVisibilityTransitionFacade}）・
 * 除名・自主退会・チャンネルメンバー行の削除・組織からの除名・ロール変更の<b>コミットの直後から</b>、受信資格を失った
 * 購読者へ MESSAGE フレームが 1 件も届かないこと、資格のある購読者は全件受信すること、新たな SUBSCRIBE が拒否される
 * ことを確かめる。再認可を 10 秒遅らせる試験用フック（{@link TestStompRevocationDelayHook}）でも 0 件であること
 * （送出ガードが止める）も確かめる。fixture は使い捨てで作り、後始末で消す。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PR-WS 既存購読への配信を受信資格の喪失と同時に止める（実 STOMP）")
class TeamContentWebSocketRevocationIT extends AbstractMySqlIntegrationTest {

    /** seed と衝突しない使い捨ての利用者 ID。 */
    private static final AtomicLong NEXT_USER_ID = new AtomicLong(996_100_000L);

    @LocalServerPort
    private int port;

    @Autowired private AuthTokenService authTokenService;
    @Autowired private SimpMessagingTemplate messagingTemplate;
    @Autowired private SimpleBrokerMessageHandler broker;
    @Autowired private ChatChannelRepository chatChannels;
    @Autowired private ChatChannelMemberRepository chatMembers;
    @Autowired private CorkboardRepository corkboards;
    @Autowired private TeamVisibilityTransitionFacade teamVisibilityTransitionFacade;
    @Autowired private MembershipService membershipService;
    @Autowired private RoleService roleService;
    @Autowired private ChatMemberService chatMemberService;
    @Autowired private TestStompRevocationDelayHook delayHook;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private PlatformTransactionManager transactions;
    @PersistenceContext private EntityManager em;

    private final List<WebSocketStompClient> clients = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> organizationIds = new ArrayList<>();
    private final List<Long> channelIds = new ArrayList<>();
    private final List<Long> boardIds = new ArrayList<>();

    @BeforeEach
    void resetHook() {
        delayHook.reset();
    }

    @AfterEach
    void cleanUp() {
        delayHook.reset();
        clients.forEach(WebSocketStompClient::stop);
        clients.clear();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (Long channelId : channelIds) {
                em.createNativeQuery("DELETE FROM chat_channel_members WHERE channel_id = :id")
                        .setParameter("id", channelId).executeUpdate();
                em.createNativeQuery("DELETE FROM chat_channels WHERE id = :id").setParameter("id", channelId)
                        .executeUpdate();
            }
            for (Long boardId : boardIds) {
                em.createNativeQuery("DELETE FROM corkboards WHERE id = :id").setParameter("id", boardId).executeUpdate();
            }
            for (Long userId : userIds) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", userId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", userId)
                        .executeUpdate();
            }
            for (Long teamId : teamIds) {
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", teamId).executeUpdate();
            }
            for (Long organizationId : organizationIds) {
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id").setParameter("id", organizationId)
                        .executeUpdate();
            }
        });
        channelIds.clear();
        boardIds.clear();
        teamIds.clear();
        organizationIds.clear();
        // users は非同期の後始末（通知など）が参照し終えるまで残す（使い捨ての ID で他の試験と衝突しない）
        userIds.clear();
    }

    @Test
    @DisplayName("V-0159-37-1: 非公開化のコミット直後から、外したサポーターの既存購読（チャット・コルクボード）へ MESSAGE が 0 件。MEMBER は全件受信")
    void 非公開化の直後から外したサポーターへ届かない() throws Exception {
        Fixture f = publicTeamWithMemberAndSupporter();
        Inbox member = new Inbox();
        Inbox supporter = new Inbox();
        StompSession memberSession = connect(f.member);
        StompSession supporterSession = connect(f.supporter);
        subscribe(memberSession, f.channelDestination(), member);
        subscribe(memberSession, f.boardDestination(), member);
        String supporterChannelSubscription = subscribe(supporterSession, f.channelDestination(), supporter);
        String supporterBoardSubscription = subscribe(supporterSession, f.boardDestination(), supporter);
        warmUp(f, member, supporter);

        privatize(f.teamId, f.admin);
        sendBurst(f, 5, Duration.ofMillis(100));

        assertThat(member.awaitCount(10, Duration.ofSeconds(10))).as("MEMBER は全件受信").isEqualTo(10);
        assertThat(supporter.quietFor(Duration.ofSeconds(2))).as("外したサポーターには非公開化以後 0 件").isZero();
        // 非公開化のコミット直後の再認可で、非公開化の前から成立していた購読そのものがブローカーから外れる
        await().atMost(Duration.ofSeconds(10)).until(() -> !subscribed(f.channelDestination(), supporterChannelSubscription)
                && !subscribed(f.boardDestination(), supporterBoardSubscription));
        // 外れた後に送った新着も届かない
        sendBurst(f, 3, Duration.ofMillis(50));
        assertThat(member.awaitCount(6, Duration.ofSeconds(10))).isEqualTo(6);
        assertThat(supporter.quietFor(Duration.ofSeconds(1))).as("購読が外れた後の新着も 0 件").isZero();
    }

    @Test
    @DisplayName("V-0159-37-2: 既存購読の再認可を 10 秒遅らせても、非公開化以後の MESSAGE は 0 件（送出ガードが止める）")
    void 再認可が遅れても届かない() throws Exception {
        Fixture f = publicTeamWithMemberAndSupporter();
        Inbox member = new Inbox();
        Inbox supporter = new Inbox();
        StompSession memberSession = connect(f.member);
        StompSession supporterSession = connect(f.supporter);
        subscribe(memberSession, f.channelDestination(), member);
        subscribe(supporterSession, f.channelDestination(), supporter);
        subscribe(supporterSession, f.boardDestination(), supporter);
        warmUp(f, member, supporter);
        delayHook.delay(Duration.ofSeconds(10));

        privatize(f.teamId, f.admin);
        sendBurst(f, 10, Duration.ofMillis(300));

        assertThat(supporter.quietFor(Duration.ofSeconds(1))).as("再認可の遅延中も 0 件").isZero();
        assertThat(member.awaitCount(10, Duration.ofSeconds(10))).as("MEMBER はチャットを全件受信").isEqualTo(10);
    }

    @Test
    @DisplayName("V-0159-37-4: 非公開化の後、外したサポーターの新たな SUBSCRIBE は拒否される")
    void 非公開化の後の新規購読は拒否() throws Exception {
        Fixture f = publicTeamWithMemberAndSupporter();
        privatize(f.teamId, f.admin);

        for (String destination : List.of(f.channelDestination(), f.boardDestination())) {
            CountDownLatch rejected = new CountDownLatch(1);
            Inbox inbox = new Inbox();
            StompSession session = connect(f.supporter, rejected);
            session.subscribe(destination, inbox);
            assertThat(rejected.await(5, TimeUnit.SECONDS)).as("SUBSCRIBE は拒否: %s", destination).isTrue();
        }
    }

    @Test
    @DisplayName("V-0159-37-3: 非公開チームのまま、除名・自主退会・チャンネルメンバー行の削除の直後から当人へ 0 件。残る MEMBER は全件受信")
    void 除名退会メンバー行削除の直後から届かない() throws Exception {
        Fixture f = privateTeamWithMembers();
        Inbox stays = new Inbox();
        Inbox removed = new Inbox();
        Inbox left = new Inbox();
        Inbox rowDeleted = new Inbox();
        subscribe(connect(f.member), f.channelDestination(), stays);
        subscribe(connect(f.removed), f.channelDestination(), removed);
        subscribe(connect(f.left), f.channelDestination(), left);
        StompSession rowDeletedSession = connect(f.rowDeleted);
        subscribe(rowDeletedSession, f.channelDestination(), rowDeleted);
        subscribe(rowDeletedSession, f.boardDestination(), rowDeleted);
        messagingTemplate.convertAndSend(f.channelDestination(), Map.of("type", "WARM_UP"));
        assertThat(removed.awaitCount(1, Duration.ofSeconds(10))).isEqualTo(1);
        assertThat(left.awaitCount(1, Duration.ofSeconds(10))).isEqualTo(1);
        assertThat(rowDeleted.awaitCount(1, Duration.ofSeconds(10))).isEqualTo(1);
        assertThat(stays.awaitCount(1, Duration.ofSeconds(10))).isEqualTo(1);
        removed.clear();
        left.clear();
        rowDeleted.clear();
        stays.clear();

        membershipService.leaveByUserAndScope(f.removed, ScopeType.TEAM, f.teamId, LeaveReason.REMOVED, f.admin);
        roleService.leaveScope(f.left, f.teamId, "TEAM");
        chatMemberService.removeMember(f.channelId, f.rowDeleted, f.admin);
        for (int i = 0; i < 3; i++) {
            messagingTemplate.convertAndSend(f.channelDestination(), Map.of("type", "MESSAGE_CREATED", "seq", i));
        }
        messagingTemplate.convertAndSend(f.boardDestination(), Map.of("eventType", "CARD_UPDATED"));

        assertThat(stays.awaitCount(3, Duration.ofSeconds(10))).as("残る MEMBER は全件受信").isEqualTo(3);
        assertThat(removed.quietFor(Duration.ofSeconds(2))).as("除名の直後から 0 件").isZero();
        assertThat(left.quietFor(Duration.ofMillis(200))).as("自主退会の直後から 0 件").isZero();
        Object boardFrame = rowDeleted.poll(Duration.ofSeconds(5));
        assertThat(boardFrame).as("チャンネル行を外しただけの MEMBER はコルクボードを受信し続ける").isNotNull();
        assertThat(rowDeleted.quietFor(Duration.ofMillis(500))).as("チャンネルの本文は 0 件").isZero();
    }

    @Test
    @DisplayName("V-0159-100-1: チーム在籍を残したまま組織のボード B の共有先（組織）から外すと B は直後から 0 件・再購読は拒否、チームのボード C は受信を続ける")
    void 共有先から外したボードだけ止まる() throws Exception {
        long user = newUser();
        long[] scope = new long[2];
        tx(() -> {
            scope[0] = TeamOrgFixtureHelper.insertOrganization(em, "PR-WS組織", "prws-o-" + shortId());
            scope[1] = TeamOrgFixtureHelper.insertTeam(em, "PR-WSチーム", "prws-t-" + shortId());
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, scope[0], RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, scope[1], RoleKind.MEMBER);
        });
        organizationIds.add(scope[0]);
        teamIds.add(scope[1]);
        long boardB = board("ORGANIZATION", scope[0], user);
        long boardC = board("TEAM", scope[1], user);
        Inbox inboxB = new Inbox();
        Inbox inboxC = new Inbox();
        StompSession session = connect(user);
        subscribe(session, "/topic/corkboard/" + boardB, inboxB);
        subscribe(session, "/topic/corkboard/" + boardC, inboxC);

        membershipService.leaveByUserAndScope(user, ScopeType.ORGANIZATION, scope[0], LeaveReason.REMOVED, null);
        for (int i = 0; i < 3; i++) {
            messagingTemplate.convertAndSend("/topic/corkboard/" + boardB, Map.of("eventType", "CARD_UPDATED", "seq", i));
            messagingTemplate.convertAndSend("/topic/corkboard/" + boardC, Map.of("eventType", "CARD_UPDATED", "seq", i));
        }

        assertThat(inboxC.awaitCount(3, Duration.ofSeconds(10))).as("許可済みのボード C は受信継続").isEqualTo(3);
        assertThat(inboxB.quietFor(Duration.ofSeconds(1))).as("外したボード B は 0 件").isZero();
        CountDownLatch rejected = new CountDownLatch(1);
        connect(user, rejected).subscribe("/topic/corkboard/" + boardB, new Inbox());
        assertThat(rejected.await(5, TimeUnit.SECONDS)).as("ボード B の再購読は拒否").isTrue();
    }

    @Test
    @DisplayName("V-0159-100-2: 公開チームでロールを下げた（ADMIN → MEMBER）直後から、ロール限定の宛先（臨時休業の確認状況）の受信が 0 件")
    void ロール変更の直後から届かない() throws Exception {
        long admin = newUser();
        long[] team = new long[1];
        tx(() -> {
            team[0] = TeamOrgFixtureHelper.insertTeam(em, "PR-WSロール", "prws-r-" + shortId());
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team[0], null);
        });
        teamIds.add(team[0]);
        String destination = "/topic/teams/" + team[0] + "/emergency-closures/1/confirmations";
        Inbox inbox = new Inbox();
        subscribe(connect(admin), destination, inbox);
        messagingTemplate.convertAndSend(destination, Map.of("type", "WARM_UP"));
        assertThat(inbox.awaitCount(1, Duration.ofSeconds(10))).isEqualTo(1);
        inbox.clear();

        // ロール変更（RoleService#changeRole と同じく、割当の変更と MembershipChangedEvent(CHANGED) を同じトランザクションで）
        tx(() -> {
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :u AND team_id = :t")
                    .setParameter("u", admin).setParameter("t", team[0]).executeUpdate();
            eventPublisher.publishEvent(new MembershipChangedEvent(admin, "TEAM", team[0],
                    MembershipChangedEvent.ChangeType.CHANGED));
        });
        for (int i = 0; i < 3; i++) {
            messagingTemplate.convertAndSend(destination, Map.of("type", "CONFIRMED", "seq", i));
        }

        assertThat(inbox.quietFor(Duration.ofSeconds(2))).as("ロールを下げた直後から 0 件").isZero();
    }

    // ───────── fixture ─────────

    private record Fixture(long teamId, long admin, long member, long supporter, long removed, long left,
                           long rowDeleted, long channelId, long boardId) {
        String channelDestination() {
            return "/topic/channels/" + channelId;
        }

        String boardDestination() {
            return "/topic/corkboard/" + boardId;
        }
    }

    private Fixture publicTeamWithMemberAndSupporter() {
        long admin = newUser();
        long member = newUser();
        long supporter = newUser();
        long[] team = new long[1];
        tx(() -> {
            team[0] = TeamOrgFixtureHelper.insertTeam(em, "PR-WS公開", "prws-p-" + shortId());
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team[0], null);
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, team[0], RoleKind.SUPPORTER);
        });
        teamIds.add(team[0]);
        long channelId = channel(team[0], admin, List.of(member, supporter));
        long boardId = board("TEAM", team[0], admin);
        return new Fixture(team[0], admin, member, supporter, 0, 0, 0, channelId, boardId);
    }

    private Fixture privateTeamWithMembers() {
        long admin = newUser();
        long member = newUser();
        long removed = newUser();
        long left = newUser();
        long rowDeleted = newUser();
        long[] team = new long[1];
        tx(() -> {
            team[0] = TeamOrgFixtureHelper.insertTeam(em, "PR-WS非公開", "prws-m-" + shortId());
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", team[0]).executeUpdate();
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team[0], null);
            for (long user : new long[] {member, removed, left, rowDeleted}) {
                MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team[0], RoleKind.MEMBER);
            }
        });
        teamIds.add(team[0]);
        long channelId = channel(team[0], admin, List.of(member, removed, left, rowDeleted));
        long boardId = board("TEAM", team[0], admin);
        return new Fixture(team[0], admin, member, 0, removed, left, rowDeleted, channelId, boardId);
    }

    private long newUser() {
        long userId = NEXT_USER_ID.incrementAndGet();
        tx(() -> MembershipTestHelper.insertActiveUser(em, userId));
        userIds.add(userId);
        return userId;
    }

    private long channel(long teamId, long owner, List<Long> members) {
        ChatChannelEntity channel = chatChannels.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PUBLIC).teamId(teamId)
                .name("PR-WS-" + UUID.randomUUID()).isPrivate(false).createdBy(owner).build());
        channelIds.add(channel.getId());
        chatMembers.save(ChatChannelMemberEntity.builder()
                .channelId(channel.getId()).userId(owner).role(ChannelMemberRole.OWNER).build());
        for (Long member : members) {
            chatMembers.save(ChatChannelMemberEntity.builder()
                    .channelId(channel.getId()).userId(member).role(ChannelMemberRole.MEMBER).build());
        }
        return channel.getId();
    }

    private long board(String scopeType, long scopeId, long owner) {
        CorkboardEntity board = corkboards.save(CorkboardEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).ownerId(owner).name("PR-WS").build());
        boardIds.add(board.getId());
        return board.getId();
    }

    private void privatize(long teamId, long admin) {
        Number version = (Number) new TransactionTemplate(transactions).execute(status ->
                em.createNativeQuery("SELECT version FROM teams WHERE id = :id").setParameter("id", teamId)
                        .getSingleResult());
        UpdateTeamRequest request = new UpdateTeamRequest();
        request.setVisibility("MEMBERS_AND_ABOVE");
        request.setVersion(version.longValue());
        request.setConfirmSupporterRemoval(true);
        teamVisibilityTransitionFacade.updateTeam(teamId, request, admin);
    }

    private void warmUp(Fixture f, Inbox member, Inbox supporter) throws InterruptedException {
        messagingTemplate.convertAndSend(f.channelDestination(), Map.of("type", "WARM_UP"));
        assertThat(member.awaitCount(1, Duration.ofSeconds(10))).as("前提: 購読が成立している").isEqualTo(1);
        assertThat(supporter.awaitCount(1, Duration.ofSeconds(10))).as("前提: 非公開化の前はサポーターも受信する")
                .isEqualTo(1);
        member.clear();
        supporter.clear();
    }

    private void sendBurst(Fixture f, int count, Duration interval) throws InterruptedException {
        for (int i = 0; i < count; i++) {
            messagingTemplate.convertAndSend(f.channelDestination(), Map.of("type", "MESSAGE_CREATED", "seq", i));
            messagingTemplate.convertAndSend(f.boardDestination(), Map.of("eventType", "CARD_UPDATED", "seq", i));
            Thread.sleep(interval.toMillis());
        }
    }

    private void tx(Runnable body) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> body.run());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 20);
    }

    // ───────── STOMP ─────────

    private StompSession connect(long userId) throws Exception {
        return connect(userId, new CountDownLatch(1));
    }

    private StompSession connect(long userId, CountDownLatch errorLatch) throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new MappingJackson2MessageConverter());
        clients.add(client);
        StompHeaders connectHeaders = new StompHeaders();
        connectHeaders.add("Authorization", "Bearer " + authTokenService.issueAccessToken(userId, List.of("USER")));
        StompSessionHandlerAdapter handler = new StompSessionHandlerAdapter() {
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
        return client.connectAsync("ws://localhost:" + port + "/ws/websocket", new WebSocketHttpHeaders(),
                connectHeaders, handler).get(10, TimeUnit.SECONDS);
    }

    /** 購読し、ブローカーの購読表に載るまで待つ。購読 ID を返す。 */
    private String subscribe(StompSession session, String destination, Inbox inbox) {
        String subscriptionId = UUID.randomUUID().toString();
        StompHeaders headers = new StompHeaders();
        headers.setId(subscriptionId);
        headers.setDestination(destination);
        session.subscribe(headers, inbox);
        await().atMost(Duration.ofSeconds(10)).until(() -> subscribed(destination, subscriptionId));
        return subscriptionId;
    }

    /** ブローカーの購読表に、その宛先の購読 ID が載っているか。 */
    private boolean subscribed(String destination, String subscriptionId) {
        var probe = MessageBuilder.withPayload(new byte[0])
                .setHeader(SimpMessageHeaderAccessor.MESSAGE_TYPE_HEADER, SimpMessageType.MESSAGE)
                .setHeader(SimpMessageHeaderAccessor.DESTINATION_HEADER, destination).build();
        return broker.getSubscriptionRegistry().findSubscriptions(probe)
                .values().stream().anyMatch(ids -> ids.contains(subscriptionId));
    }

    /** 受信フレームを積むだけのハンドラ。 */
    private static final class Inbox implements StompFrameHandler {
        private final BlockingQueue<Object> frames = new LinkedBlockingQueue<>();

        @Override
        @NonNull
        public Type getPayloadType(@NonNull StompHeaders headers) {
            return Object.class;
        }

        @Override
        public void handleFrame(@NonNull StompHeaders headers, Object payload) {
            frames.offer(payload != null ? payload : "NULL");
        }

        Object poll(Duration timeout) throws InterruptedException {
            return frames.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        /** 指定件数が届くまで（最大 timeout）待ち、届いた件数を返す。 */
        int awaitCount(int expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            int count = 0;
            while (count < expected && System.nanoTime() < deadline) {
                if (frames.poll(100, TimeUnit.MILLISECONDS) != null) {
                    count++;
                }
            }
            return count;
        }

        /** 指定時間待って届いた件数（0 件であるべき側の観測）。 */
        int quietFor(Duration window) throws InterruptedException {
            Thread.sleep(window.toMillis());
            int count = frames.size();
            frames.clear();
            return count;
        }

        void clear() {
            frames.clear();
        }
    }
}
