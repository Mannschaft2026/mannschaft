package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageBookmarkEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageBookmarkRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.entity.TimelineBookmarkEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelineBookmarkRepository;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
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
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 範囲外スコープ（村）の資源を ID 指定で開く経路・集約の閉鎖（陣 A3-5 検分対応 H1〜H3・M1・L1）の実 HTTP 統合試験。
 *
 * <p>村に実在する掲示板スレッド・タイムライン投稿を作り、4 人格（村の権限者 HEADMAN・村の所属者 VILLAGER・非所属・他村の権限者）で、
 * 閉鎖（{@link ExtendedScopeClosed}）／開放の両方を確かめる。</p>
 * <ul>
 *   <li>(AC1) 閉鎖中、<b>見える人</b>（村の権限者・所属者）には 403 {@code FEATURE_GATE_001}。</li>
 *   <li>(AC2・L1) 閉鎖中、<b>見えない人</b>（非所属・他村）には従来どおりの応答（{@code FEATURE_GATE_001} ではない。
 *       範囲外 ID の実在を漏らさない）。</li>
 *   <li>(AC3) 開放中は誰にも {@code FEATURE_GATE_001} を返さない（従来どおり）。</li>
 *   <li>(AC4・H3) 閉鎖中の集約（ユーザー投稿一覧・ブックマーク一覧・マイタイムライン・参加チャンネル一覧）から村の投稿が消え、開放中は出る。</li>
 * </ul>
 */
@DisplayName("範囲外スコープの ID 指定経路・集約の閉鎖（陣 A3-5 検分対応）実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeTypeIdRouteIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final String MARK = "A35IDROUTE";

    private static final long HEADMAN_ID = 926_120_701L;
    private static final long VILLAGER_ID = 926_120_702L;
    private static final long OUTSIDER_ID = 926_120_703L;
    private static final long OTHER_VILLAGE_HEADMAN_ID = 926_120_704L;
    /** 村を抜けた元の所属者（自分が書いた投稿・スレッド・メッセージだけが村に残っている）。 */
    private static final long FORMER_ID = 926_120_705L;

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private VillageRepository villageRepository;
    @Autowired
    private VillageMembershipRepository villageMembershipRepository;
    @Autowired
    private BulletinThreadRepository threadRepository;
    @Autowired
    private TimelinePostRepository postRepository;
    @Autowired
    private TimelineBookmarkRepository bookmarkRepository;
    @Autowired
    private ChatChannelRepository chatChannelRepository;
    @Autowired
    private ChatChannelMemberRepository chatChannelMemberRepository;
    @Autowired
    private ChatMessageRepository chatMessageRepository;
    @Autowired
    private ChatMessageBookmarkRepository chatMessageBookmarkRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        // 更新・削除の経路（PATCH / DELETE 等）が資源を壊すため、試験ごとに作り直す
        cleanup(jdbc);
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        String ids = Arrays.stream(Persona.values()).map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b).orElseThrow();
        jdbc.update("DELETE FROM chat_message_bookmarks WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM chat_messages WHERE channel_id IN "
                + "(SELECT c.id FROM (SELECT id FROM chat_channels WHERE name LIKE '" + MARK + "%') c)");
        jdbc.update("DELETE FROM chat_channel_members WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM chat_channels WHERE name LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM timeline_bookmarks WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM timeline_posts WHERE content LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM bulletin_threads WHERE title LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM village_memberships WHERE subject_id IN (" + ids + ")");
        jdbc.update("DELETE FROM villages WHERE slug LIKE 'a35v-%'");
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        fixture = null;
    }

    // =====================================================================
    // ID 指定経路
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @ExtendedScopeClosed
    @DisplayName("(AC1・AC2) 閉鎖中: 見える人は 403 FEATURE_GATE_001、見えない人は閉鎖コードを返さない（L1）")
    void 閉鎖中のID指定経路(Route route, Persona persona) throws Exception {
        MvcResult result = mockMvc.perform(build(route).with(as(persona))).andReturn();
        String body = result.getResponse().getContentAsString();
        if (route.gatedFor(persona)) {
            assertThat(result.getResponse().getStatus()).as("%s × %s: %s", route, persona, body).isEqualTo(403);
            assertThat(body).as("%s × %s", route, persona).contains(GATE_CODE);
        } else {
            assertThat(body).as("%s × %s は存在を漏らす閉鎖コードを返さない", route, persona).doesNotContain(GATE_CODE);
            // L1: 見えない人の応答（ステータスとエラーコード）は、開放中の従来の応答とまったく同じ
            int closedStatus = result.getResponse().getStatus();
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
    }

    private static String errorCodeOf(String body) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"error\":\\{\"code\":\"([A-Za-z0-9_]+)\"").matcher(body);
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

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @DisplayName("(AC3) 開放中は誰にも FEATURE_GATE_001 を返さない（従来どおり）")
    void 開放中は従来どおり(Route route, Persona persona) throws Exception {
        MvcResult result = mockMvc.perform(build(route).with(as(persona))).andReturn();
        assertThat(result.getResponse().getContentAsString()).as("%s × %s", route, persona).doesNotContain(GATE_CODE);
    }

    static Stream<Arguments> cases() {
        return Arrays.stream(Route.values())
                .flatMap(r -> Stream.of(Persona.values()).map(p -> Arguments.of(r, p)));
    }

    // =====================================================================
    // 集約（H3）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中: ユーザー投稿一覧・ブックマーク一覧・マイタイムライン・参加チャンネル一覧に村の投稿が出ない")
    void 閉鎖中の集約から村の投稿が消える() throws Exception {
        assertThat(aggregates(Persona.VILLAGER)).as("村の投稿を含まない").isEmpty();
        assertThat(aggregates(Persona.HEADMAN)).as("本人の村投稿も含まない").isEmpty();
    }

    @Test
    @DisplayName("(AC4) 開放中: 集約に村の投稿が出る（従来どおり）")
    void 開放中の集約は従来どおり() throws Exception {
        assertThat(aggregates(Persona.VILLAGER)).as("村の投稿を含む").isNotEmpty();
    }

    /** 3 つの集約の応答本文のうち、村の投稿の目印（本文マーカー・投稿 ID）を含むものの名前。 */
    private java.util.List<String> aggregates(Persona viewer) throws Exception {
        java.util.List<String> hits = new java.util.ArrayList<>();
        String posts = mockMvc.perform(request(HttpMethod.GET,
                        "/api/v1/timeline/users/" + HEADMAN_ID + "/posts").with(as(viewer)))
                .andReturn().getResponse().getContentAsString();
        if (viewer == Persona.HEADMAN ? posts.contains(MARK) : posts.contains(MARK + "-village-post")) {
            hits.add("users/{id}/posts");
        }
        String bookmarks = mockMvc.perform(request(HttpMethod.GET, "/api/v1/timeline/bookmarks").with(as(viewer)))
                .andReturn().getResponse().getContentAsString();
        if (bookmarks.contains("\"timelinePostId\":" + fixture.villagePostId())) {
            hits.add("bookmarks");
        }
        String chatBookmarks = mockMvc.perform(request(HttpMethod.GET, "/api/v1/chat/bookmarks").with(as(viewer)))
                .andReturn().getResponse().getContentAsString();
        if (chatBookmarks.contains("\"messageId\":" + fixture.lobbyMessageId())) {
            hits.add("chat/bookmarks");
        }
        String channels = mockMvc.perform(request(HttpMethod.GET, "/api/v1/chat/channels").with(as(viewer)))
                .andReturn().getResponse().getContentAsString();
        if (channels.contains(MARK + "-lobby")) {
            hits.add("chat/channels");
        }
        String my = mockMvc.perform(request(HttpMethod.GET, "/api/v1/timeline/my").with(as(viewer)))
                .andReturn().getResponse().getContentAsString();
        if (my.contains(MARK + "-village-post")) {
            hits.add("timeline/my");
        }
        return hits;
    }

    // =====================================================================
    // 定義
    // =====================================================================

    enum Route {
        THREAD_DETAIL(HttpMethod.GET, "/api/v1/bulletin/threads/{tid}", null),
        THREAD_REPLIES(HttpMethod.GET, "/api/v1/bulletin/threads/{tid}/replies", null),
        THREAD_REPLY_POST(HttpMethod.POST, "/api/v1/bulletin/threads/{tid}/replies", "{\"body\":\"r\"}"),
        THREAD_READ(HttpMethod.POST, "/api/v1/bulletin/threads/{tid}/read", null),
        THREAD_ATTACHMENTS(HttpMethod.GET, "/api/v1/bulletin/threads/{tid}/attachments", null),
        THREAD_PIN(HttpMethod.PATCH, "/api/v1/bulletin/threads/{tid}/pin", "{\"pinned\":true}"),
        THREAD_DELETE(HttpMethod.DELETE, "/api/v1/bulletin/threads/{tid}", null),
        THREAD_READERS(HttpMethod.GET, "/api/v1/bulletin/threads/{tid}/readers", null),
        THREAD_REACTION_SUMMARY(HttpMethod.GET, "/api/v1/bulletin/reactions/summary?targetType=THREAD&targetId={tid}", null),
        // 陣 A3-5b（リアクションの対象）: 対象 ID 指定の追加・一覧・削除と、チャットのメッセージ ID 指定のリアクション
        THREAD_REACTION_POST(HttpMethod.POST, "/api/v1/bulletin/reactions",
                "{\"targetType\":\"THREAD\",\"targetId\":{tid},\"emoji\":\"👍\"}"),
        THREAD_REACTION_LIST(HttpMethod.GET, "/api/v1/bulletin/reactions?targetType=THREAD&targetId={tid}", null),
        THREAD_REACTION_DELETE(HttpMethod.DELETE,
                "/api/v1/bulletin/reactions?targetType=THREAD&targetId={tid}&emoji=%F0%9F%91%8D", null),
        CHAT_MSG_REACTION_POST(HttpMethod.POST, "/api/v1/chat/messages/{lmid}/reactions", "{\"emoji\":\"👍\"}"),
        CHAT_MSG_REACTION_DELETE(HttpMethod.DELETE, "/api/v1/chat/messages/{lmid}/reactions?emoji=%F0%9F%91%8D", null),
        CHAT_VILLAGE_LOBBY_MESSAGES(HttpMethod.GET, "/api/v1/chat/channels/{cid}/messages", null),
        CHAT_VILLAGE_LOBBY_DETAIL(HttpMethod.GET, "/api/v1/chat/channels/{cid}", null),
        POST_DETAIL(HttpMethod.GET, "/api/v1/timeline/posts/{pid}", null),
        POST_REPLIES(HttpMethod.GET, "/api/v1/timeline/posts/{pid}/replies", null),
        POST_PATCH(HttpMethod.PATCH, "/api/v1/timeline/posts/{pid}", "{\"content\":\"x\"}"),
        POST_DELETE(HttpMethod.DELETE, "/api/v1/timeline/posts/{pid}", null),
        POST_REACTION(HttpMethod.POST, "/api/v1/timeline/posts/{pid}/reactions", "{\"emoji\":\"👍\"}"),
        POST_POLL(HttpMethod.GET, "/api/v1/timeline/posts/{pid}/poll", null),
        POST_BOOKMARK(HttpMethod.POST, "/api/v1/timeline/bookmarks/{pid}", null),
        POST_REPLY_INHERIT(HttpMethod.POST, "/api/v1/timeline/posts",
                "{\"content\":\"" + MARK + "-reply\",\"scopeType\":\"PUBLIC\",\"parentId\":{pid}}"),
        POST_REPOST(HttpMethod.POST, "/api/v1/timeline/posts",
                "{\"content\":\"" + MARK + "-repost\",\"scopeType\":\"PUBLIC\",\"repostOfId\":{pid}}"),
        // 元の所属者（村を抜けた本人）が自分の書いたものを書き換える経路。本人でも閉鎖中は 403 FEATURE_GATE_001
        POST_PATCH_OWNER(HttpMethod.PATCH, "/api/v1/timeline/posts/{opid}", "{\"content\":\"x\"}", true),
        POST_DELETE_OWNER(HttpMethod.DELETE, "/api/v1/timeline/posts/{opid}", null, true),
        POST_PIN_OWNER(HttpMethod.POST, "/api/v1/timeline/posts/{opid}/pin", null, true),
        THREAD_UPDATE_OWNER(HttpMethod.PUT, "/api/v1/bulletin/threads/{otid}", "{\"title\":\"t\",\"body\":\"b\"}", true),
        THREAD_DELETE_OWNER(HttpMethod.DELETE, "/api/v1/bulletin/threads/{otid}", null, true),
        CHAT_MSG_EDIT_OWNER(HttpMethod.PATCH, "/api/v1/chat/messages/{omid}", "{\"body\":\"x\"}", true),
        CHAT_MSG_DELETE_OWNER(HttpMethod.DELETE, "/api/v1/chat/messages/{omid}", null, true);

        final HttpMethod method;
        final String path;
        final String body;
        /** 村を抜けた元の所属者が書き手（本人）の資源を指す経路か。 */
        final boolean ownedByFormer;

        Route(HttpMethod method, String path, String body) {
            this(method, path, body, false);
        }

        Route(HttpMethod method, String path, String body, boolean ownedByFormer) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.ownedByFormer = ownedByFormer;
        }

        /** 閉鎖中に 403 FEATURE_GATE_001 を返すべき人か（見える人、または自分の書いた資源の本人）。 */
        boolean gatedFor(Persona persona) {
            return persona.canSeeVillage || (ownedByFormer && persona == Persona.FORMER_MEMBER);
        }
    }

    enum Persona {
        /** 村の権限者（HEADMAN）。村の中身が見える。 */
        HEADMAN(HEADMAN_ID, true),
        /** 村の所属者（VILLAGER）。村の中身が見える。 */
        VILLAGER(VILLAGER_ID, true),
        /** どの村にも所属しない。 */
        OUTSIDER(OUTSIDER_ID, false),
        /** 他の村（他テナント）の権限者。 */
        OTHER_VILLAGE_HEADMAN(OTHER_VILLAGE_HEADMAN_ID, false),
        /** 村を抜けた元の所属者。自分が書いたもの以外は見えない。 */
        FORMER_MEMBER(FORMER_ID, false);

        final long userId;
        final boolean canSeeVillage;

        Persona(long userId, boolean canSeeVillage) {
            this.userId = userId;
            this.canSeeVillage = canSeeVillage;
        }
    }

    private record Fixture(UUID villageId, Long threadId, Long villagePostId, Long channelId,
                           Long ownerPostId, Long ownerThreadId, Long ownerMessageId, Long lobbyMessageId) {
    }

    private Fixture createFixture() {
        for (Persona p : Persona.values()) {
            MembershipTestHelper.insertActiveUser(em, p.userId);
        }
        VillageEntity village = saveVillage("main");
        VillageEntity other = saveVillage("other");
        saveMember(village, HEADMAN_ID, VillageRole.HEADMAN);
        saveMember(village, VILLAGER_ID, VillageRole.VILLAGER);
        saveMember(other, OTHER_VILLAGE_HEADMAN_ID, VillageRole.HEADMAN);
        // 元の所属者: 村を抜けている（left_at あり）。自分の書いたものだけが村に残る
        villageMembershipRepository.save(VillageMembershipEntity.builder()
                .villageId(village.getId())
                .subjectType(VillageSubjectType.USER)
                .subjectId(FORMER_ID)
                .role(VillageRole.VILLAGER)
                .joinedAt(LocalDateTime.now().minusDays(10))
                .leftAt(LocalDateTime.now().minusDays(1))
                .build());

        BulletinThreadEntity thread = threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(ScopeType.VILLAGE)
                .scopeId(0L)
                .scopeVillageId(village.getId())
                .authorId(HEADMAN_ID)
                .title(MARK + "-thread")
                .body("b")
                .build());
        TimelinePostEntity post = postRepository.save(TimelinePostEntity.builder()
                .scopeType(PostScopeType.VILLAGE)
                .scopeId(0L)
                .scopeVillageId(village.getId())
                .userId(HEADMAN_ID)
                .content(MARK + "-village-post")
                .status(PostStatus.PUBLISHED)
                .build());
        bookmarkRepository.save(TimelineBookmarkEntity.builder()
                .userId(VILLAGER_ID).timelinePostId(post.getId()).createdAt(LocalDateTime.now()).build());
        bookmarkRepository.save(TimelineBookmarkEntity.builder()
                .userId(HEADMAN_ID).timelinePostId(post.getId()).createdAt(LocalDateTime.now()).build());
        ChatChannelEntity channel = chatChannelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.VILLAGE_LOBBY)
                .villageId(village.getId())
                .name(MARK + "-lobby")
                .createdBy(HEADMAN_ID)
                .build());
        for (long uid : new long[]{HEADMAN_ID, VILLAGER_ID}) {
            chatChannelMemberRepository.save(ChatChannelMemberEntity.builder()
                    .channelId(channel.getId()).userId(uid).build());
        }
        BulletinThreadEntity ownerThread = threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(ScopeType.VILLAGE)
                .scopeId(0L)
                .scopeVillageId(village.getId())
                .authorId(FORMER_ID)
                .title(MARK + "-owner-thread")
                .body("b")
                .build());
        TimelinePostEntity ownerPost = postRepository.save(TimelinePostEntity.builder()
                .scopeType(PostScopeType.VILLAGE)
                .scopeId(0L)
                .scopeVillageId(village.getId())
                .userId(FORMER_ID)
                .content(MARK + "-owner-post")
                .status(PostStatus.PUBLISHED)
                .build());
        ChatMessageEntity ownerMessage = chatMessageRepository.save(ChatMessageEntity.builder()
                .channelId(channel.getId()).senderId(FORMER_ID).body(MARK + "-owner-message").build());
        ChatMessageEntity lobbyMessage = chatMessageRepository.save(ChatMessageEntity.builder()
                .channelId(channel.getId()).senderId(HEADMAN_ID).body(MARK + "-lobby-message").build());
        chatMessageBookmarkRepository.save(ChatMessageBookmarkEntity.builder()
                .messageId(lobbyMessage.getId()).userId(VILLAGER_ID).createdAt(LocalDateTime.now()).build());
        return new Fixture(village.getId(), thread.getId(), post.getId(), channel.getId(),
                ownerPost.getId(), ownerThread.getId(), ownerMessage.getId(), lobbyMessage.getId());
    }

    private VillageEntity saveVillage(String tag) {
        return villageRepository.save(VillageEntity.builder()
                .slug("a35v-" + tag + "-" + UUID.randomUUID().toString().substring(0, 8))
                .name("A3-5 " + tag)
                .type(VillageType.COMMUNITY)
                .joinPolicy(VillageJoinPolicy.FREE)
                .visibility(VillageVisibility.PUBLIC)
                .bulletinVisibility(VillageBulletinVisibility.MEMBERS_ONLY)
                .build());
    }

    private void saveMember(VillageEntity village, long userId, VillageRole role) {
        villageMembershipRepository.save(VillageMembershipEntity.builder()
                .villageId(village.getId())
                .subjectType(VillageSubjectType.USER)
                .subjectId(userId)
                .role(role)
                .joinedAt(LocalDateTime.now())
                .build());
    }

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles("USER");
    }

    private static MockHttpServletRequestBuilder build(Route route) {
        String path = route.path.replace("{tid}", String.valueOf(fixture.threadId()))
                .replace("{pid}", String.valueOf(fixture.villagePostId()))
                .replace("{cid}", String.valueOf(fixture.channelId()))
                .replace("{opid}", String.valueOf(fixture.ownerPostId()))
                .replace("{otid}", String.valueOf(fixture.ownerThreadId()))
                .replace("{omid}", String.valueOf(fixture.ownerMessageId()))
                .replace("{lmid}", String.valueOf(fixture.lobbyMessageId()));
        MockHttpServletRequestBuilder b = request(route.method, path);
        if (route.body != null) {
            b = b.contentType(MediaType.APPLICATION_JSON)
                    .content(route.body.replace("{pid}", String.valueOf(fixture.villagePostId()))
                            .replace("{tid}", String.valueOf(fixture.threadId())));
        }
        return b;
    }
}
