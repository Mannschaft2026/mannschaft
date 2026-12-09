package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 範囲外スコープ（大会・ディビジョンの掲示板スレッド、イベントチャット、大会連絡チャット）の ID 指定経路の閉鎖
 * （陣 A3-5 検分対応 M-new2）の実 HTTP 統合試験。
 *
 * <p>閉鎖中、<b>見える人</b>（大会は主催組織 ADMIN と、投稿権が要らない経路での参加チームのメンバー。イベントチャットは
 * イベントのスコープ所属者）には 403 {@code FEATURE_GATE_001}。<b>見えない人・権限が足りない人</b>は、閉鎖コードではなく
 * <b>従来の応答（ステータスとエラーコードまで、開放中とまったく同じ）</b>を受ける。開放中は呼び出しを実行して比べる。</p>
 */
@DisplayName("範囲外スコープ（大会スレッド・イベントチャット・大会連絡チャット）の ID 指定経路の閉鎖 実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeTypeTournamentRouteIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final String MARK = "A35TRT";

    private static final long ORG_ADMIN_ID = 926_120_711L;
    private static final long PART_MEMBER_ID = 926_120_712L;
    private static final long OUTSIDER_ID = 926_120_713L;
    private static final long FOREIGN_ADMIN_ID = 926_120_714L;

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private TeamRepository teamRepository;
    @Autowired
    private OrganizationRepository organizationRepository;
    @Autowired
    private BulletinThreadRepository threadRepository;
    @Autowired
    private BulletinReplyRepository replyRepository;
    @Autowired
    private ChatChannelRepository channelRepository;
    @Autowired
    private ChatMessageRepository messageRepository;
    @Autowired
    private EventRepository eventRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    enum Persona {
        /** 主催組織の ADMIN。大会の閲覧も投稿もできる。 */
        ORG_ADMIN(ORG_ADMIN_ID),
        /** 参加チームの一般メンバー。大会は閲覧のみ、イベントチャットは所属者として見える。 */
        PART_MEMBER(PART_MEMBER_ID),
        /** どこにも所属しない。 */
        OUTSIDER(OUTSIDER_ID),
        /** 他テナントの組織 ADMIN。 */
        FOREIGN_ADMIN(FOREIGN_ADMIN_ID);

        final long userId;

        Persona(long userId) {
            this.userId = userId;
        }
    }

    /** 経路の定義。{@code space}: T=大会スレッド・D=ディビジョンスレッド・TCHAT=大会連絡チャット・ECHAT=イベントチャット。 */
    record Route(String name, HttpMethod method, String path, String body, String space, boolean needsPost) {

        /** 閉鎖中に 403 FEATURE_GATE_001 を返すべき人か。 */
        boolean gatedFor(Persona persona) {
            return switch (space) {
                case "ECHAT" -> persona == Persona.PART_MEMBER;
                default -> persona == Persona.ORG_ADMIN || (!needsPost && persona == Persona.PART_MEMBER);
            };
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private record Fixture(Long tournamentId, Long divisionId, Long tThreadId, Long dThreadId,
                           Long tReplyId, Long dReplyId, Long tournamentChatId, Long eventChatId) {
    }

    @BeforeEach
    void ensureFixture() {
        // 開放中の実行が資源を書き換える（削除など）ため、試験ごとに作り直す
        cleanup(jdbc);
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        String ids = ORG_ADMIN_ID + "," + PART_MEMBER_ID + "," + OUTSIDER_ID + "," + FOREIGN_ADMIN_ID;
        jdbc.update("DELETE FROM chat_messages WHERE channel_id IN "
                + "(SELECT c.id FROM (SELECT id FROM chat_channels WHERE name LIKE '" + MARK + "%') c)");
        jdbc.update("DELETE FROM chat_channels WHERE name LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM bulletin_replies WHERE thread_id IN "
                + "(SELECT t.id FROM (SELECT id FROM bulletin_threads WHERE title LIKE '" + MARK + "%') t)");
        jdbc.update("DELETE FROM bulletin_threads WHERE title LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM events WHERE slug LIKE 'a35trt-%'");
        jdbc.update("DELETE FROM tournament_contact_space WHERE scope_id IN "
                + "(SELECT x.id FROM (SELECT id FROM tournaments WHERE name LIKE '" + MARK + "%') x)");
        jdbc.update("DELETE FROM tournament_contact_space WHERE scope_id IN "
                + "(SELECT x.id FROM (SELECT d.id FROM tournament_divisions d WHERE d.name LIKE '" + MARK + "%') x)");
        jdbc.update("DELETE FROM tournament_participants WHERE division_id IN "
                + "(SELECT x.id FROM (SELECT id FROM tournament_divisions WHERE name LIKE '" + MARK + "%') x)");
        jdbc.update("DELETE FROM tournament_divisions WHERE name LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM tournaments WHERE name LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM memberships WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM teams WHERE slug LIKE 'a35trt-%'");
        jdbc.update("DELETE FROM organizations WHERE slug LIKE 'a35trt-%'");
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        fixture = null;
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 見える人は 403 FEATURE_GATE_001、それ以外は開放中とまったく同じ応答（ステータス・エラーコード）")
    void 閉鎖中(Route route, Persona persona) throws Exception {
        MvcResult closed = mockMvc.perform(build(route).with(as(persona))).andReturn();
        String body = closed.getResponse().getContentAsString();
        if (route.gatedFor(persona)) {
            assertThat(closed.getResponse().getStatus()).as("%s × %s: %s", route, persona, body).isEqualTo(403);
            assertThat(body).as("%s × %s", route, persona).contains(GATE_CODE);
            return;
        }
        assertThat(body).as("%s × %s は閉鎖コードを返さない", route, persona).doesNotContain(GATE_CODE);
        int closedStatus = closed.getResponse().getStatus();
        String closedCode = errorCodeOf(body);
        setClosure(false);
        try {
            MvcResult open = mockMvc.perform(build(route).with(as(persona))).andReturn();
            assertThat(closedStatus).as("%s × %s 開放中と同じステータス", route, persona)
                    .isEqualTo(open.getResponse().getStatus());
            assertThat(closedCode).as("%s × %s 開放中と同じエラーコード", route, persona)
                    .isEqualTo(errorCodeOf(open.getResponse().getContentAsString()));
        } finally {
            setClosure(true);
        }
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @DisplayName("開放中: 誰にも FEATURE_GATE_001 を返さない（従来どおり）")
    void 開放中(Route route, Persona persona) throws Exception {
        MvcResult open = mockMvc.perform(build(route).with(as(persona))).andReturn();
        assertThat(open.getResponse().getContentAsString()).as("%s × %s", route, persona).doesNotContain(GATE_CODE);
    }

    static Stream<Arguments> cases() {
        List<Route> routes = new java.util.ArrayList<>();
        for (String space : new String[]{"T", "D"}) {
            String t = "/api/v1/bulletin/threads/{" + space + "thread}";
            routes.add(new Route(space + "_THREAD_DETAIL", HttpMethod.GET, t, null, space, false));
            routes.add(new Route(space + "_THREAD_REPLIES", HttpMethod.GET, t + "/replies", null, space, false));
            routes.add(new Route(space + "_THREAD_ATTACHMENTS", HttpMethod.GET, t + "/attachments", null, space, false));
            routes.add(new Route(space + "_THREAD_READERS", HttpMethod.GET, t + "/readers", null, space, false));
            routes.add(new Route(space + "_THREAD_READ", HttpMethod.POST, t + "/read", null, space, false));
            routes.add(new Route(space + "_THREAD_REACTION_SUMMARY", HttpMethod.GET,
                    "/api/v1/bulletin/reactions/summary?targetType=THREAD&targetId={" + space + "thread}", null, space, false));
            routes.add(new Route(space + "_THREAD_REPLY_POST", HttpMethod.POST, t + "/replies", "{\"body\":\"r\"}", space, true));
            routes.add(new Route(space + "_THREAD_PIN", HttpMethod.PATCH, t + "/pin", "{\"pinned\":true}", space, true));
            routes.add(new Route(space + "_THREAD_UPDATE", HttpMethod.PUT, t,
                    "{\"title\":\"t\",\"body\":\"b\"}", space, true));
            routes.add(new Route(space + "_THREAD_DELETE", HttpMethod.DELETE, t, null, space, true));
            routes.add(new Route(space + "_REPLY_ATTACHMENTS", HttpMethod.GET,
                    "/api/v1/bulletin/replies/{" + space + "reply}/attachments", null, space, false));
            routes.add(new Route(space + "_REPLY_REPLY_POST", HttpMethod.POST,
                    "/api/v1/bulletin/replies/{" + space + "reply}/replies", "{\"body\":\"r\"}", space, true));
            routes.add(new Route(space + "_REPLY_UPDATE", HttpMethod.PUT,
                    "/api/v1/bulletin/replies/{" + space + "reply}", "{\"body\":\"r\"}", space, true));
            routes.add(new Route(space + "_REPLY_DELETE", HttpMethod.DELETE,
                    "/api/v1/bulletin/replies/{" + space + "reply}", null, space, true));
        }
        routes.add(new Route("TCHAT_DETAIL", HttpMethod.GET, "/api/v1/chat/channels/{tchat}", null, "TCHAT", false));
        routes.add(new Route("TCHAT_MESSAGES", HttpMethod.GET, "/api/v1/chat/channels/{tchat}/messages", null, "TCHAT", false));
        routes.add(new Route("TCHAT_MESSAGE_POST", HttpMethod.POST, "/api/v1/chat/channels/{tchat}/messages",
                "{\"body\":\"x\"}", "TCHAT", true));
        routes.add(new Route("ECHAT_DETAIL", HttpMethod.GET, "/api/v1/chat/channels/{echat}", null, "ECHAT", false));
        routes.add(new Route("ECHAT_MESSAGES", HttpMethod.GET, "/api/v1/chat/channels/{echat}/messages", null, "ECHAT", false));
        routes.add(new Route("ECHAT_MESSAGE_POST", HttpMethod.POST, "/api/v1/chat/channels/{echat}/messages",
                "{\"body\":\"x\"}", "ECHAT", false));
        return routes.stream().flatMap(r -> Stream.of(Persona.values()).map(p -> Arguments.of(r, p)));
    }

    // =====================================================================
    // フィクスチャ
    // =====================================================================

    private Fixture createFixture() {
        for (long id : new long[]{ORG_ADMIN_ID, PART_MEMBER_ID, OUTSIDER_ID, FOREIGN_ADMIN_ID}) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long orgId = organization("main");
        Long foreignOrgId = organization("foreign");
        Long teamId = team("part");

        MembershipTestHelper.insertMembership(em, ORG_ADMIN_ID, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION,
                orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, ORG_ADMIN_ID, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, FOREIGN_ADMIN_ID, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION,
                foreignOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, FOREIGN_ADMIN_ID, "ADMIN", null, foreignOrgId);
        MembershipTestHelper.insertMembership(em, PART_MEMBER_ID, com.mannschaft.app.membership.domain.ScopeType.TEAM,
                teamId, RoleKind.MEMBER);

        Long tournamentId = tournament(orgId, MARK + " 大会 " + suffix, ORG_ADMIN_ID);
        Long divisionId = division(tournamentId, MARK + " ディビジョン " + suffix);
        participant(divisionId, teamId);

        BulletinThreadEntity tThread = thread(ScopeType.TOURNAMENT, tournamentId, "t-thread");
        BulletinThreadEntity dThread = thread(ScopeType.TOURNAMENT_DIVISION, divisionId, "d-thread");
        BulletinReplyEntity tReply = replyRepository.save(BulletinReplyEntity.builder()
                .threadId(tThread.getId()).authorId(ORG_ADMIN_ID).body("r").build());
        BulletinReplyEntity dReply = replyRepository.save(BulletinReplyEntity.builder()
                .threadId(dThread.getId()).authorId(ORG_ADMIN_ID).body("r").build());

        Long tournamentChatId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TOURNAMENT_CHAT)
                .name(MARK + "-tournament-chat")
                .isPrivate(false)
                .sourceType("TOURNAMENT")
                .sourceId(tournamentId)
                .createdBy(ORG_ADMIN_ID)
                .build()).getId();
        messageRepository.save(ChatMessageEntity.builder()
                .channelId(tournamentChatId).senderId(ORG_ADMIN_ID).body("m").build());
        contactSpace("TOURNAMENT", tournamentId, "BULLETIN", 0L);
        contactSpace("TOURNAMENT", tournamentId, "CHAT", tournamentChatId);
        contactSpace("TOURNAMENT_DIVISION", divisionId, "BULLETIN", 0L);

        EventEntity event = eventRepository.save(EventEntity.builder()
                .scopeType(EventScopeType.TEAM).scopeId(teamId)
                .slug("a35trt-" + suffix)
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .build());
        Long eventChatId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.EVENT_CHAT)
                .teamId(teamId)
                .name(MARK + "-event-chat")
                .isPrivate(false)
                .sourceType("EVENT")
                .sourceId(event.getId())
                .createdBy(PART_MEMBER_ID)
                .build()).getId();
        messageRepository.save(ChatMessageEntity.builder()
                .channelId(eventChatId).senderId(PART_MEMBER_ID).body("m").build());

        return new Fixture(tournamentId, divisionId, tThread.getId(), dThread.getId(), tReply.getId(), dReply.getId(),
                tournamentChatId, eventChatId);
    }

    private BulletinThreadEntity thread(ScopeType scopeType, Long scopeId, String title) {
        return threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).authorId(ORG_ADMIN_ID)
                .title(MARK + "-" + title).body("b").build());
    }

    private Long organization(String tag) {
        return organizationRepository.save(OrganizationEntity.builder()
                .slug("a35trt-" + tag + "-" + UUID.randomUUID().toString().substring(0, 8)).name(MARK + " " + tag)
                .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(false)
                .build()).getId();
    }

    private Long team(String tag) {
        return teamRepository.save(TeamEntity.builder()
                .slug("a35trt-" + tag + "-" + UUID.randomUUID().toString().substring(0, 8))
                .name(MARK + " " + tag).visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false)
                .build()).getId();
    }

    private Long tournament(Long orgId, String name, Long createdBy) {
        em.createNativeQuery(
                        "INSERT INTO tournaments (organization_id, name, format, sport, "
                                + "win_points, draw_points, loss_points, has_draw, has_sets, "
                                + "has_extra_time, has_penalties, score_unit_label, league_round_type, "
                                + "knockout_legs, visibility, status, version, created_by, created_at, updated_at) "
                                + "VALUES (:orgId, :name, 'LEAGUE', 'SOCCER', "
                                + "3, 1, 0, 1, 0, "
                                + "0, 0, '点', 'SINGLE', "
                                + "1, 'PUBLIC', 'OPEN', 0, :createdBy, NOW(), NOW())")
                .setParameter("orgId", orgId)
                .setParameter("name", name)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournaments WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long division(Long tid, String name) {
        em.createNativeQuery(
                        "INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                                + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) "
                                + "VALUES (:tid, :name, 1, 0, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", tid)
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournament_divisions WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private void participant(Long divId, Long teamId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_participants (division_id, team_id, status, joined_at) "
                                + "VALUES (:divId, :teamId, 'REGISTERED', NOW())")
                .setParameter("divId", divId)
                .setParameter("teamId", teamId)
                .executeUpdate();
    }

    private void contactSpace(String scopeType, Long scopeId, String kind, Long refId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_contact_space (id, scope_type, scope_id, space_kind, ref_id, is_public, "
                                + "created_at, updated_at) "
                                + "VALUES (UNHEX(REPLACE(UUID(), '-', '')), :st, :sid, :kind, :ref, 0, NOW(), NOW())")
                .setParameter("st", scopeType)
                .setParameter("sid", scopeId)
                .setParameter("kind", kind)
                .setParameter("ref", refId)
                .executeUpdate();
    }

    // =====================================================================
    // 補助
    // =====================================================================

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles("USER");
    }

    private static MockHttpServletRequestBuilder build(Route route) {
        String path = route.path()
                .replace("{Tthread}", String.valueOf(fixture.tThreadId()))
                .replace("{Dthread}", String.valueOf(fixture.dThreadId()))
                .replace("{Treply}", String.valueOf(fixture.tReplyId()))
                .replace("{Dreply}", String.valueOf(fixture.dReplyId()))
                .replace("{tchat}", String.valueOf(fixture.tournamentChatId()))
                .replace("{echat}", String.valueOf(fixture.eventChatId()));
        MockHttpServletRequestBuilder b = request(route.method(), path);
        if (route.body() != null) {
            b = b.contentType(MediaType.APPLICATION_JSON).content(route.body());
        }
        return b;
    }

    private static String errorCodeOf(String body) {
        Matcher m = Pattern.compile("\"error\":\\{\"code\":\"([A-Za-z0-9_]+)\"").matcher(body);
        return m.find() ? m.group(1) : "";
    }

    /** テスト内で閉鎖キーを切り替える（リスナーと同じ upsert とキャッシュ破棄）。true で閉鎖（OFF）。 */
    private void setClosure(boolean closed) {
        FeatureFlagEntity entity = featureFlagRepository.findByFlagKey(ExtendedScopeClosed.CLOSURE_KEY)
                .orElseGet(() -> FeatureFlagEntity.builder().flagKey(ExtendedScopeClosed.CLOSURE_KEY)
                        .description("テスト用: 範囲外 API の閉鎖キー").build());
        entity.updateFlag(!closed, null);
        featureFlagRepository.save(entity);
        Cache flags = cacheManager.getCache("featureFlags");
        if (flags != null) {
            flags.evict(ExtendedScopeClosed.CLOSURE_KEY);
        }
    }
}
