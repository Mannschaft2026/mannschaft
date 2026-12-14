package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.translation.entity.ContentTranslationEntity;
import com.mannschaft.app.translation.entity.TranslationConfigEntity;
import com.mannschaft.app.translation.repository.ContentTranslationRepository;
import com.mannschaft.app.translation.repository.TranslationConfigRepository;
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

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 範囲外スコープ（委員会 COMMITTEE）・範囲外のコンテンツ種別（ナレッジベース KNOWLEDGE_BASE）の資源を ID 指定で開く残りの経路と、
 * 一覧からの除外（戦役 CMP-261201-2347 陣 A3-5b）の実 HTTP 統合試験。
 *
 * <p>通知（委員会スコープ）・確認通知（委員会スコープ）・受信箱・翻訳（ナレッジベースの原文）を実在させ、
 * 権限あり（本人・チーム管理者）／権限なし（部外者）／他テナント（他チームの管理者）× 閉鎖／開放で確かめる。</p>
 * <ul>
 *   <li>(AC1) 閉鎖中、<b>見える人</b>には 403 {@code FEATURE_GATE_001}。</li>
 *   <li>(AC2) 閉鎖中、<b>見えない人</b>には従来どおりの応答（状態コード・エラーコードとも開放中と同一。存在を漏らさない）。</li>
 *   <li>(AC3) 開放中は誰にも {@code FEATURE_GATE_001} を返さない（従来どおり）。</li>
 *   <li>(AC4) 閉鎖中の一覧（通知一覧・未読件数・受信箱・保留中の確認通知・翻訳一覧）から範囲外の要素が消え、開放中は出る。
 *       範囲内の要素（チームの通知・ブログの翻訳）は閉鎖中も出る。</li>
 * </ul>
 */
@DisplayName("範囲外スコープの ID 指定経路の残り・一覧の除外（陣 A3-5b）実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeByIdRemainderIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final String MARK = "A35BID";
    private static final String SLUG_PREFIX = "a35b-";

    private static final long OWNER_ID = 926_120_801L;
    private static final long OUTSIDER_ID = 926_120_802L;
    private static final long OTHER_TENANT_ADMIN_ID = 926_120_803L;

    private static final long KB_SOURCE_ID = 926_127_001L;
    private static final long BLOG_SOURCE_ID = 926_127_002L;
    private static final long KB_NEW_SOURCE_ID = 926_127_003L;
    /** 原文種別の表記揺れ（小文字・ハイフン・前後空白）で保存されたナレッジベースの翻訳。 */
    private static final long KB_VARIANT_SOURCE_ID = 926_127_004L;
    private static final long KB_VARIANT2_SOURCE_ID = 926_127_005L;

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private NotificationRepository notificationRepository;
    @Autowired
    private ContentTranslationRepository contentTranslationRepository;
    @Autowired
    private TranslationConfigRepository translationConfigRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        // 更新・削除・確認の経路が資源を書き換えるため、試験ごとに作り直す
        cleanup(jdbc);
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        String ids = Arrays.stream(Persona.values()).map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b).orElseThrow();
        jdbc.update("DELETE FROM inbox_item_states WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM inbox_label_links WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM notification_labels WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM notifications WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM confirmable_notification_recipients WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM confirmable_notifications WHERE title LIKE '" + MARK + "%'");
        jdbc.update("DELETE FROM content_translations WHERE source_id IN ("
                + KB_SOURCE_ID + "," + BLOG_SOURCE_ID + "," + KB_NEW_SOURCE_ID + ","
                + KB_VARIANT_SOURCE_ID + "," + KB_VARIANT2_SOURCE_ID + ")");
        jdbc.update("DELETE FROM translation_assignments WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM translation_configs WHERE scope_type = 'TEAM' AND scope_id IN "
                + "(SELECT t.id FROM (SELECT id FROM teams WHERE slug LIKE '" + SLUG_PREFIX + "%') t)");
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM memberships WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        jdbc.update("DELETE FROM teams WHERE slug LIKE '" + SLUG_PREFIX + "%'");
        fixture = null;
    }

    // =====================================================================
    // ID 指定経路
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @ExtendedScopeClosed
    @DisplayName("(AC1・AC2) 閉鎖中: 見える人は 403 FEATURE_GATE_001、見えない人は開放中と同じ応答（存在を漏らさない）")
    void 閉鎖中のID指定経路(Route route, Persona persona) throws Exception {
        MvcResult result = mockMvc.perform(build(route).with(as(persona))).andReturn();
        String body = result.getResponse().getContentAsString();
        if (route.gatedFor(persona)) {
            assertThat(result.getResponse().getStatus()).as("%s × %s: %s", route, persona, body).isEqualTo(403);
            assertThat(body).as("%s × %s", route, persona).contains(GATE_CODE);
        } else {
            assertThat(body).as("%s × %s は存在を漏らす閉鎖コードを返さない", route, persona).doesNotContain(GATE_CODE);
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

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cases")
    @DisplayName("(AC3) 開放中は誰にも FEATURE_GATE_001 を返さない（従来どおり）")
    void 開放中は従来どおり(Route route, Persona persona) throws Exception {
        MvcResult result = mockMvc.perform(build(route).with(as(persona))).andReturn();
        assertThat(result.getResponse().getContentAsString()).as("%s × %s", route, persona).doesNotContain(GATE_CODE);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("openOwnerRoutes")
    @DisplayName("(AC3) 開放中は本人・管理者の範囲外の資源への操作が成功する（2xx。閉鎖キー ON の回帰）")
    void 開放中は本人の操作が成功する(Route route) throws Exception {
        MvcResult result = mockMvc.perform(build(route).with(as(Persona.OWNER))).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s: %s", route, result.getResponse().getContentAsString())
                .isBetween(200, 299);
    }

    static Stream<Arguments> cases() {
        return Arrays.stream(Route.values())
                .flatMap(r -> Stream.of(Persona.values()).map(p -> Arguments.of(r, p)));
    }

    static Stream<Route> openOwnerRoutes() {
        return Arrays.stream(Route.values()).filter(r -> r.succeedsWhenOpen);
    }

    // =====================================================================
    // 一覧（除外）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中: 通知一覧・未読件数・受信箱・保留中の確認通知・翻訳一覧から範囲外の要素が消え、範囲内は残る")
    void 閉鎖中の一覧から範囲外が消える() throws Exception {
        Lists closed = lists();
        assertThat(closed.outOfScopeHits()).as("範囲外の要素を含まない").isEmpty();
        assertThat(closed.inScopeHits()).as("範囲内の要素は従来どおり出る")
                .containsExactlyInAnyOrder("notifications", "inbox", "confirmable/pending", "translations");

        setClosure(false);
        try {
            long openUnread = unreadCount();
            assertThat(closed.unreadCount()).as("未読件数は委員会の未読 1 件を数えない").isEqualTo(openUnread - 1);
        } finally {
            setClosure(true);
        }
    }

    @Test
    @DisplayName("(AC4) 開放中: 一覧に範囲外の要素が出る（従来どおり）")
    void 開放中の一覧は従来どおり() throws Exception {
        Lists open = lists();
        assertThat(open.outOfScopeHits())
                .containsExactlyInAnyOrder("notifications", "inbox", "confirmable/pending", "translations");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中の全件既読は範囲外（委員会）の通知を既読にしない")
    void 閉鎖中の全件既読は範囲外を書き換えない() throws Exception {
        mockMvc.perform(request(HttpMethod.POST, "/api/v1/notifications/read-all").with(as(Persona.OWNER)))
                .andReturn();
        assertThat(isRead(fixture.committeeNotificationId())).as("委員会の通知は未読のまま").isFalse();
        assertThat(isRead(fixture.teamNotificationId())).as("チームの通知は既読になる").isTrue();
    }

    @Test
    @DisplayName("(AC4) 開放中の全件既読は委員会の通知も既読にする（従来どおり）")
    void 開放中の全件既読は従来どおり() throws Exception {
        mockMvc.perform(request(HttpMethod.POST, "/api/v1/notifications/read-all").with(as(Persona.OWNER)))
                .andReturn();
        assertThat(isRead(fixture.committeeNotificationId())).isTrue();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中の受信箱の一括アーカイブは範囲外（委員会）の通知をスキップし、範囲内だけ処理する")
    void 閉鎖中の一括操作は範囲外をスキップする() throws Exception {
        String body = bulkArchive();
        assertThat(body).as(body).contains("\"processed\":1").contains("\"skipped\":1");
        assertThat(archivedCount(fixture.committeeNotificationId())).as("委員会の通知はアーカイブされない").isZero();
        assertThat(archivedCount(fixture.teamNotificationId())).as("チームの通知はアーカイブされる").isEqualTo(1);
    }

    @Test
    @DisplayName("(AC4) 開放中の受信箱の一括アーカイブは委員会の通知も処理する（従来どおり）")
    void 開放中の一括操作は従来どおり() throws Exception {
        String body = bulkArchive();
        assertThat(body).as(body).contains("\"processed\":2").contains("\"skipped\":0");
        assertThat(archivedCount(fixture.committeeNotificationId())).isEqualTo(1);
    }

    private String bulkArchive() throws Exception {
        String json = "{\"action\":\"ARCHIVE\",\"items\":["
                + "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + fixture.committeeNotificationId() + "},"
                + "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + fixture.teamNotificationId() + "}]}";
        MvcResult r = mockMvc.perform(request(HttpMethod.POST, "/api/v1/inbox/bulk")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(json)
                        .with(as(Persona.OWNER)))
                .andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return r.getResponse().getContentAsString();
    }

    private int archivedCount(Long notificationId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM inbox_item_states WHERE user_id = ? "
                        + "AND source_type = 'NOTIFICATION' AND source_id = ? AND archived_at IS NOT NULL",
                Integer.class, Persona.OWNER.userId, notificationId);
        return n == null ? 0 : n;
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中の翻訳一覧・集計は、原文種別が表記揺れ（小文字・ハイフン・空白）のナレッジベースも除外する")
    void 閉鎖中の翻訳一覧は表記揺れのナレッジベースも除外する() throws Exception {
        saveTranslation(fixture.teamId(), "knowledge-base", KB_VARIANT_SOURCE_ID);
        saveTranslation(fixture.teamId(), " Knowledge_Base ", KB_VARIANT2_SOURCE_ID);

        String list = get("/api/v1/teams/" + fixture.teamId() + "/translations?size=100");
        assertThat(list).as("範囲外は表記に関わらず出ない").doesNotContain(MARK + "-knowledge-base")
                .doesNotContain(MARK + "- Knowledge_Base ").doesNotContain(MARK + "-KNOWLEDGE_BASE");
        assertThat(list).as("範囲内は出る").contains(MARK + "-BLOG_POST");
        assertThat(get("/api/v1/teams/" + fixture.teamId() + "/translations/dashboard"))
                .as("集計はブログの 1 件だけ").contains("\"totalTranslations\":1");

        setClosure(false);
        try {
            String open = get("/api/v1/teams/" + fixture.teamId() + "/translations?size=100");
            assertThat(open).as("開放中は表記揺れの行も従来どおり出る")
                    .contains(MARK + "-knowledge-base").contains(MARK + "- Knowledge_Base ");
            assertThat(get("/api/v1/teams/" + fixture.teamId() + "/translations/dashboard"))
                    .contains("\"totalTranslations\":4");
        } finally {
            setClosure(true);
        }
    }

    private record Lists(List<String> outOfScopeHits, List<String> inScopeHits, long unreadCount) {
    }

    private Lists lists() throws Exception {
        List<String> out = new java.util.ArrayList<>();
        List<String> in = new java.util.ArrayList<>();
        String notifications = get("/api/v1/notifications?size=100");
        if (notifications.contains(MARK + "-committee-notif")) {
            out.add("notifications");
        }
        if (notifications.contains(MARK + "-team-notif")) {
            in.add("notifications");
        }
        String inbox = get("/api/v1/inbox?size=100");
        if (inbox.contains(MARK + "-committee-notif")) {
            out.add("inbox");
        }
        if (inbox.contains(MARK + "-team-notif")) {
            in.add("inbox");
        }
        String pending = get("/api/v1/me/confirmable-notifications/pending");
        if (pending.contains("\"id\":" + fixture.committeeRecipientId() + ",")) {
            out.add("confirmable/pending");
        }
        if (pending.contains("\"id\":" + fixture.teamRecipientId() + ",")) {
            in.add("confirmable/pending");
        }
        String translations = get("/api/v1/teams/" + fixture.teamId() + "/translations?size=100");
        if (translations.contains("\"KNOWLEDGE_BASE\"")) {
            out.add("translations");
        }
        if (translations.contains("\"BLOG_POST\"")) {
            in.add("translations");
        }
        return new Lists(out, in, unreadCount());
    }

    private long unreadCount() throws Exception {
        Matcher m = Pattern.compile("\"(?:count|unreadCount)\":(\\d+)").matcher(get("/api/v1/notifications/unread-count"));
        assertThat(m.find()).as("未読件数の応答").isTrue();
        return Long.parseLong(m.group(1));
    }

    private String get(String path) throws Exception {
        MvcResult r = mockMvc.perform(request(HttpMethod.GET, path).with(as(Persona.OWNER))).andReturn();
        assertThat(r.getResponse().getStatus()).as("GET %s: %s", path, r.getResponse().getContentAsString())
                .isEqualTo(200);
        return r.getResponse().getContentAsString();
    }

    private boolean isRead(Long notificationId) {
        Boolean read = jdbc.queryForObject("SELECT is_read FROM notifications WHERE id = ?", Boolean.class,
                notificationId);
        return Boolean.TRUE.equals(read);
    }

    // =====================================================================
    // 定義
    // =====================================================================

    /** 誰に見えるか。 */
    enum Visibility {
        /** 本人（通知・確認通知の受信者、受信箱の持ち主）。 */
        OWNER_ONLY,
        /** チームの所属者（翻訳の閲覧・管理）。本試験では OWNER がチーム管理者。 */
        TEAM_MEMBER,
        /** トークンの所持者（未ログインでも確認できる公開の確認）。誰でも見える扱い。 */
        TOKEN_HOLDER
    }

    enum Route {
        NOTIFICATION_READ(HttpMethod.POST, "/api/v1/notifications/{cn}/read", null, Visibility.OWNER_ONLY, true),
        NOTIFICATION_UNREAD(HttpMethod.POST, "/api/v1/notifications/{cnr}/unread", null, Visibility.OWNER_ONLY, true),
        NOTIFICATION_SNOOZE(HttpMethod.POST, "/api/v1/notifications/{cn}/snooze",
                "{\"snoozedUntil\":\"2099-01-01T00:00:00+09:00\"}", Visibility.OWNER_ONLY, true),
        CONFIRMABLE_DETAIL(HttpMethod.GET, "/api/v1/me/confirmable-notifications/{cc}", null,
                Visibility.OWNER_ONLY, true),
        CONFIRMABLE_CONFIRM(HttpMethod.POST, "/api/v1/me/confirmable-notifications/{cc}/confirm", null,
                Visibility.OWNER_ONLY, true),
        CONFIRMABLE_TOKEN(HttpMethod.POST, "/api/v1/public/confirm/{token}", null, Visibility.TOKEN_HOLDER, true),
        INBOX_SNOOZE_NOTIFICATION(HttpMethod.POST, "/api/v1/inbox/snooze",
                "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":{cn},\"snoozedUntil\":\"2099-01-01T00:00:00+09:00\"}",
                Visibility.OWNER_ONLY, true),
        INBOX_ARCHIVE_CONFIRMABLE(HttpMethod.POST, "/api/v1/inbox/archive",
                "{\"sourceType\":\"CONFIRMABLE\",\"sourceId\":{ccr}}", Visibility.OWNER_ONLY, true),
        INBOX_SUGGEST_APPLY_NOTIFICATION(HttpMethod.POST, "/api/v1/inbox/labels/suggest-apply",
                "{\"name\":\"a35b\",\"color\":\"#336699\",\"sourceType\":\"NOTIFICATION\",\"sourceId\":{cn}}",
                Visibility.OWNER_ONLY, true),
        TRANSLATION_DETAIL(HttpMethod.GET, "/api/v1/teams/{team}/translations/{kb}", null, Visibility.TEAM_MEMBER, true),
        TRANSLATION_UPDATE(HttpMethod.PUT, "/api/v1/teams/{team}/translations/{kb}",
                "{\"title\":\"x\",\"version\":0}", Visibility.TEAM_MEMBER, true),
        TRANSLATION_STATUS(HttpMethod.PATCH, "/api/v1/teams/{team}/translations/{kb}/status",
                "{\"status\":\"IN_REVIEW\",\"version\":0}", Visibility.TEAM_MEMBER, true),
        TRANSLATION_PUBLISH(HttpMethod.PATCH, "/api/v1/teams/{team}/translations/{kb}/publish", null,
                Visibility.TEAM_MEMBER, true),
        TRANSLATION_DELETE(HttpMethod.DELETE, "/api/v1/teams/{team}/translations/{kb}", null,
                Visibility.TEAM_MEMBER, true),
        TRANSLATION_FOR_CONTENT(HttpMethod.GET, "/api/v1/teams/{team}/translations/content"
                + "?contentType=KNOWLEDGE_BASE&contentId=" + KB_SOURCE_ID + "&language=en", null,
                Visibility.TEAM_MEMBER, true),
        TRANSLATION_FOR_CONTENT_ALL(HttpMethod.GET, "/api/v1/teams/{team}/translations/content/all"
                + "?contentType=KNOWLEDGE_BASE&contentId=" + KB_SOURCE_ID, null, Visibility.TEAM_MEMBER, true),
        TRANSLATION_CREATE(HttpMethod.POST, "/api/v1/teams/{team}/translations",
                "{\"contentType\":\"KNOWLEDGE_BASE\",\"contentId\":" + KB_NEW_SOURCE_ID
                        + ",\"language\":\"en\",\"title\":\"t\",\"body\":\"b\"}", Visibility.TEAM_MEMBER, true),
        TRANSLATION_MARK_STALE(HttpMethod.POST, "/api/v1/teams/{team}/translations/mark-stale"
                + "?contentType=KNOWLEDGE_BASE&contentId=" + KB_SOURCE_ID, null, Visibility.TEAM_MEMBER, true),
        TRANSLATION_ASSIGN_CREATE(HttpMethod.POST, "/api/v1/teams/{team}/translations/assignments",
                "{\"translationId\":{kb},\"assigneeId\":" + OWNER_ID + "}", Visibility.TEAM_MEMBER, true),
        TRANSLATION_ASSIGN_LIST(HttpMethod.GET, "/api/v1/teams/{team}/translations/assignments?translationId={kb}",
                null, Visibility.TEAM_MEMBER, true);

        final HttpMethod method;
        final String path;
        final String body;
        final Visibility visibility;
        /** 開放中、本人（チーム管理者）の操作が 2xx で成功するか（閉鎖キー ON の回帰）。 */
        final boolean succeedsWhenOpen;

        Route(HttpMethod method, String path, String body, Visibility visibility, boolean succeedsWhenOpen) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.visibility = visibility;
            this.succeedsWhenOpen = succeedsWhenOpen;
        }

        /** 閉鎖中に 403 FEATURE_GATE_001 を返すべき人か（その資源を見る権限のある人）。 */
        boolean gatedFor(Persona persona) {
            return switch (visibility) {
                case OWNER_ONLY, TEAM_MEMBER -> persona == Persona.OWNER;
                case TOKEN_HOLDER -> true;
            };
        }
    }

    enum Persona {
        /** 委員会の通知・確認通知の受信者で、翻訳を持つチームの管理者。 */
        OWNER(OWNER_ID),
        /** どこにも所属せず、通知も届いていない。 */
        OUTSIDER(OUTSIDER_ID),
        /** 他チーム（他テナント）の管理者。 */
        OTHER_TENANT_ADMIN(OTHER_TENANT_ADMIN_ID);

        final long userId;

        Persona(long userId) {
            this.userId = userId;
        }
    }

    private record Fixture(Long teamId, Long committeeNotificationId, Long committeeReadNotificationId,
                           Long teamNotificationId, Long committeeConfirmableId, Long committeeRecipientId,
                           String committeeToken, Long teamRecipientId, Long kbTranslationId) {
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A3-5b 対象チーム", SLUG_PREFIX + "team-" + suffix);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "A3-5b 他テナント", SLUG_PREFIX + "other-" + suffix);
        for (Persona p : Persona.values()) {
            MembershipTestHelper.insertActiveUser(em, p.userId);
        }
        MembershipTestHelper.insertMembership(em, OWNER_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, OWNER_ID, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, OTHER_TENANT_ADMIN_ID, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, OTHER_TENANT_ADMIN_ID, "ADMIN", otherTeamId, null);
        em.flush();

        Long committeeNotification = saveNotification(NotificationScopeType.COMMITTEE, 1L, "-committee-notif", false);
        Long committeeRead = saveNotification(NotificationScopeType.COMMITTEE, 1L, "-committee-notif-read", true);
        Long teamNotification = saveNotification(NotificationScopeType.TEAM, teamId, "-team-notif", false);

        Long committeeConfirmable = insertConfirmable("COMMITTEE", 1L, MARK + "-committee-conf");
        String committeeToken = UUID.randomUUID().toString();
        Long committeeRecipient = insertRecipient(committeeConfirmable, OWNER_ID, committeeToken);
        Long teamConfirmable = insertConfirmable("TEAM", teamId, MARK + "-team-conf");
        Long teamRecipient = insertRecipient(teamConfirmable, OWNER_ID, UUID.randomUUID().toString());

        translationConfigRepository.save(TranslationConfigEntity.builder()
                .scopeType("TEAM").scopeId(teamId)
                .enabledLanguages(new java.util.ArrayList<>(List.of("en")))
                .build());
        Long kb = saveTranslation(teamId, "KNOWLEDGE_BASE", KB_SOURCE_ID);
        saveTranslation(teamId, "BLOG_POST", BLOG_SOURCE_ID);

        return new Fixture(teamId, committeeNotification, committeeRead, teamNotification, committeeConfirmable,
                committeeRecipient, committeeToken, teamRecipient, kb);
    }

    private Long saveNotification(NotificationScopeType scopeType, Long scopeId, String titleSuffix, boolean read) {
        NotificationEntity n = notificationRepository.save(NotificationEntity.builder()
                .userId(OWNER_ID)
                .notificationType("A35B_TEST")
                .title(MARK + titleSuffix)
                .body("b")
                .sourceType("A35B_TEST")
                .scopeType(scopeType)
                .scopeId(scopeId)
                .isRead(read)
                .readAt(read ? LocalDateTime.now() : null)
                .createdAt(LocalDateTime.now())
                .build());
        return n.getId();
    }

    private Long insertConfirmable(String scopeType, Long scopeId, String title) {
        jdbc.update("INSERT INTO confirmable_notifications "
                        + "(source_type, scope_type, scope_id, title, created_by, priority, status, "
                        + "total_recipient_count, delivery_status, delivered_count, unconfirmed_count, "
                        + "unconfirmed_visibility, created_at, updated_at) "
                        + "VALUES ('EMERGENCY_CLOSURE', ?, ?, ?, ?, 'NORMAL', 'ACTIVE', "
                        + "1, 'DELIVERED', 1, 1, 'CREATOR_AND_ADMIN', NOW(), NOW())",
                scopeType, scopeId, title, OWNER_ID);
        return jdbc.queryForObject("SELECT id FROM confirmable_notifications WHERE title = ?", Long.class, title);
    }

    private Long insertRecipient(Long confirmableId, long userId, String token) {
        jdbc.update("INSERT INTO confirmable_notification_recipients "
                        + "(confirmable_notification_id, user_id, confirm_token, is_confirmed, created_at) "
                        + "VALUES (?, ?, ?, 0, NOW())",
                confirmableId, userId, token);
        return jdbc.queryForObject("SELECT id FROM confirmable_notification_recipients WHERE confirm_token = ?",
                Long.class, token);
    }

    private Long saveTranslation(Long teamId, String sourceType, long sourceId) {
        return contentTranslationRepository.save(ContentTranslationEntity.builder()
                .scopeType("TEAM").scopeId(teamId)
                .sourceType(sourceType).sourceId(sourceId)
                .language("en")
                .translatedTitle(MARK + "-" + sourceType).translatedBody("b").translatedExcerpt("e")
                .status("DRAFT")
                .translatorId(OWNER_ID)
                .sourceUpdatedAt(LocalDateTime.now())
                .build()).getId();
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

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles("USER");
    }

    private static MockHttpServletRequestBuilder build(Route route) {
        MockHttpServletRequestBuilder b = request(route.method, substitute(route.path));
        if (route.body != null) {
            b = b.contentType(MediaType.APPLICATION_JSON).content(substitute(route.body));
        }
        return b;
    }

    private static String substitute(String template) {
        return template.replace("{team}", String.valueOf(fixture.teamId()))
                .replace("{cnr}", String.valueOf(fixture.committeeReadNotificationId()))
                .replace("{cn}", String.valueOf(fixture.committeeNotificationId()))
                .replace("{ccr}", String.valueOf(fixture.committeeRecipientId()))
                .replace("{cc}", String.valueOf(fixture.committeeConfirmableId()))
                .replace("{token}", fixture.committeeToken())
                .replace("{kb}", String.valueOf(fixture.kbTranslationId()));
    }
}
