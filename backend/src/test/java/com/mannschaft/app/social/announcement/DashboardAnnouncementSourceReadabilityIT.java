package com.mannschaft.app.social.announcement;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.teamgroup.entity.OrgTeamGroupEntity;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability.SourceState;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261231-1620 の S 区分（出陣で書く試験）: 元の判定の部品 {@link AnnouncementSourceReadability} の実データの表（AC-1620-9）、
 * 途中失敗（AC-1620-12）、SQL 本数（AC-1620-13 (a)〜(g3)）。試練の {@code DashboardAnnouncementSourceEligibilityIT} の
 * 「S の骨子」を実装したもの。主体の構成と元の作り方は試練と同じ（組織 X・他組織 Y・X に所属する T1）。
 *
 * <p>上書きの組は {@code OrgAnnouncementDelegatedPreviewIT} と同じにして TestContext を共有する（構成キーを増やさない）。
 * 途中失敗はその組の spy（{@link com.mannschaft.app.payment.service.PaymentGateService}・
 * {@link AnnouncementPreviewSourceService}）に注入する。</p>
 *
 * <p>SQL 本数は {@link SqlIntentCounter}（statement_inspector）で数える。各計測の前に同じ呼び出しを 1 回して役割のキャッシュ等を
 * 温め、2 回目を数える。ページ全体（ダッシュボード 1 回）と部品だけ（{@link AnnouncementSourceReadability#classify} 1 回）を
 * 分けて数え、部品には実際に件数ぶんの告知が渡ったこと（戻り値の件数）も主張する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@org.springframework.test.context.TestPropertySource(properties = {
        "mannschaft.storage.endpoint=http://127.0.0.1:19002",
        "mannschaft.storage.access-key=preview-it-key",
        "mannschaft.storage.secret-key=preview-it-signing-secret",
        "mannschaft.storage.bucket=preview-it"
})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1620 S 元の判定の部品（実データの表・途中失敗・SQL 本数）")
class DashboardAnnouncementSourceReadabilityIT extends AbstractMySqlIntegrationTest {

    // OrgAnnouncementDelegatedPreviewIT と同じ上書き構成にして TestContext を共有する
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.mannschaft.app.payment.service.PaymentGateService previewPaymentGateService;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private AnnouncementPreviewSourceService previewSourceService;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate paywallEligibilityGate;

    // 固定時計の工場メソッドも同じもの（OrgAnnouncementDelegatedPreviewIT#fixedWallClock）を指す。@TestBean の構成キーは工場メソッド
    // （宣言クラスを含む）で決まるため、同じ時刻を返す同名のメソッドを自クラスに置くと別の構成キーになり、TestContext を共有できない
    @TestBean(name = "wallClock",
            methodName = "com.mannschaft.app.social.announcement.OrgAnnouncementDelegatedPreviewIT#fixedWallClock")
    private Clock wallClock;

    @Autowired private MockMvc mockMvc;
    @Autowired private DashboardService dashboardService;
    @Autowired private AnnouncementSourceReadability readability;
    @Autowired private RoleResolver roleResolver;
    @Autowired private OrgAnnouncementAudienceAccess audienceAccess;
    @Autowired private com.mannschaft.app.social.announcement.audience.AnnouncementAudienceMatcher audienceMatcher;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long orgX;
    private Long orgY;
    private Long t1;
    private String t1Slug;
    private String orgXSlug;
    private Long author;
    private Long authorY;
    private final Map<String, Long> people = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        reset(previewPaymentGateService, previewSourceService);
        key = UUID.randomUUID().toString().substring(0, 8);
        orgXSlug = "s7s-x-" + key;
        orgX = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織X", orgXSlug);
        orgY = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの他組織Y", "s7s-y-" + key);
        t1Slug = "s7s-t1-" + key;
        t1 = TeamOrgFixtureHelper.insertTeam(em, "S7SのT1", t1Slug);
        affiliate(t1, orgX, null);

        author = saveUser("author-" + key);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, author, "ADMIN", null, orgX);
        authorY = saveUser("author-y-" + key);
        MembershipTestHelper.insertMembership(em, authorY, ScopeType.ORGANIZATION, orgY, RoleKind.MEMBER);

        people.clear();
        people.put("T1M", teamPerson("t1m", t1, RoleKind.MEMBER));
        Long t1a = teamPerson("t1a", t1, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, t1a, "ADMIN", t1, null);
        people.put("T1A", t1a);
        people.put("T1S", teamPerson("t1s", t1, RoleKind.SUPPORTER));
        people.put("OM", orgPerson("om", RoleKind.MEMBER));
        Long oa = orgPerson("oa", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, oa, "ADMIN", null, orgX);
        people.put("OA", oa);
        Long od = orgPerson("od", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, od, "DEPUTY_ADMIN", null, orgX);
        people.put("OD", od);
        people.put("OS", orgPerson("os", RoleKind.SUPPORTER));
        Long osm = teamPerson("osm", t1, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, osm, ScopeType.ORGANIZATION, orgX, RoleKind.SUPPORTER);
        people.put("OSM", osm);
        Long sa = saveUser("sa-" + key);
        MembershipTestHelper.insertUserRole(em, sa, "SYSTEM_ADMIN", null, null);
        people.put("SA", sa);
        people.put("N", saveUser("n-" + key));
        em.flush();
    }

    // ═════════════════════ AC-1620-9 元の判定の表（部品の戻り値） ═════════════════════

    /**
     * 元の判定（告知自身の課金は含めない）を、試練の表と同じ行（主体×元）で見る。直属の役割はダッシュボードと同じく
     * {@link RoleResolver#resolveViewerRolesFresh} の 1 回の結果を渡す。
     */
    @ParameterizedTest(name = "{0} 告知={1}/{2} 元={3} 主体={4} → {5}")
    @CsvSource({
            // 元を読めない（F00）
            "AC-1620-1, ORG, PUBLIC, BLOG_MEMBERS, OS, DENIED",
            "AC-1620-1, ORG, PUBLIC, BLOG_MEMBERS, T1S, DENIED",
            "AC-1620-2, ORG, PUBLIC, BLOG_PRIVATE, OM, DENIED",
            "AC-1620-2, ORG, PUBLIC, BLOG_ADMINS, T1A, DENIED",
            // 元ブログの課金 HIDDEN は管理者も DENIED
            "AC-1620-3, ORG, MEMBERS, BLOG_HIDDEN, OA, DENIED",
            "AC-1620-3, TEAM, MEMBERS, BLOG_HIDDEN, T1A, DENIED",
            // 元ブログの課金 LOCKED: 記事の所有スコープの ADMIN だけ FULL
            "AC-1620-4, ORG, MEMBERS, BLOG_LOCKED, OM, LOCKED",
            "AC-1620-4, ORG, MEMBERS, BLOG_LOCKED, T1A, LOCKED",
            "AC-1620-13, ORG, MEMBERS, BLOG_LOCKED, OD, LOCKED",
            "AC-1620-13, ORG, MEMBERS, BLOG_LOCKED, OA, FULL",
            "AC-1620-8, TEAM, MEMBERS, BLOG_LOCKED, T1M, LOCKED",
            "AC-1620-8, TEAM, MEMBERS, BLOG_LOCKED, T1A, FULL",
            // SYSTEM_ADMIN は部外者（N）と同じ: 元ブログの課金を素通ししない
            "AC-1620-13, ORG, PUBLIC, BLOG_LOCKED, SA, LOCKED",
            "AC-1620-13, ORG, PUBLIC, BLOG_LOCKED, N, LOCKED",
            "AC-1620-13, ORG, PUBLIC, BLOG_PUBLIC, N, FULL",
            // 元を読める（直属・委任）
            "AC-1620-5, ORG, MEMBERS, BLOG_MEMBERS, OM, FULL",
            "AC-1620-5, ORG, MEMBERS, BLOG_MEMBERS, T1M, FULL",
            // D9: 直属（組織 SUPPORTER）で拒否 → 委任（宛先チームの MEMBER）で許可
            "AC-1620-5, ORG, SUPPORTERS, BLOG_MEMBERS, OSM, FULL",
            // 掲示板: 読める／所有スコープの不一致は DENIED
            "AC-1620-6, ORG, SUPPORTERS, BULLETIN, OS, FULL",
            "AC-1620-6, ORG, SUPPORTERS, BULLETIN, T1S, FULL",
            "AC-1620-6, ORG, MEMBERS, BULLETIN_FOREIGN, OM, DENIED",
            "AC-1620-6, TEAM, MEMBERS, BULLETIN, T1M, FULL",
            // 対象外の種別は元を見ない
            "AC-1620-7, ORG, MEMBERS, TODO, OM, NOT_APPLICABLE",
            // 個人ブログ（所有スコープが無い記事）を指す告知は DENIED
            "AC-1620-6, ORG, PUBLIC, BLOG_PERSONAL, OM, DENIED",
            // 告知の所有スコープと記事の所有スコープの不一致（チーム告知が組織の記事を指す）は DENIED
            "AC-1620-6, TEAM, PUBLIC, BLOG_OTHER_SCOPE, T1M, DENIED",
    })
    @DisplayName("S AC-1620-9 元の判定（FULL／LOCKED／DENIED／NOT_APPLICABLE）が主体×元の表どおり")
    void 元の判定の表(String ac, String scope, String feedVisibility, String source, String who, SourceState expected) {
        boolean teamScope = "TEAM".equals(scope);
        AnnouncementFeedEntity feed = makeFeed(teamScope, feedVisibility, source, orgX);
        flushAndClear();
        Long viewer = people.get(who);

        Map<Long, SourceState> states = readability.classify(List.of(feed), viewer, directRoles(viewer, List.of(feed)));

        assertThat(states).as(ac + " " + scope + " 元=" + source + " 主体=" + who).containsEntry(feed.getId(), expected);
    }

    @Test
    @DisplayName("S AC-1620-9 告知自身の課金は元の判定に含めない（D8: 告知 LOCKED×元を読める → 元の判定は FULL）")
    void 告知の課金は元の判定に含めない() {
        AnnouncementFeedEntity feed = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", orgX);
        addGate(false, "ANNOUNCEMENT", feed.getId(), false);
        flushAndClear();
        Long om = people.get("OM");

        assertThat(readability.classify(List.of(feed), om, directRoles(om, List.of(feed))))
                .containsEntry(feed.getId(), SourceState.FULL);
    }

    @Test
    @DisplayName("S AC-1620-13(f) 所有スコープの混在: チーム・組織 X・組織 Y の告知を 1 回で判定し、同じ記事を別の期待所有スコープの告知が指せば片方だけ DENIED")
    void 所有スコープの混在() throws Exception {
        Long orgBlog = saveBlog(false, Visibility.MEMBERS_AND_ABOVE, orgX);
        AnnouncementFeedEntity orgFeed = feed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BLOG_POST,
                orgBlog, AnnouncementVisibility.MEMBERS_AND_ABOVE);
        AnnouncementFeedEntity teamFeedSameBlog = feed(AnnouncementScopeType.TEAM, t1, AnnouncementSourceType.BLOG_POST,
                orgBlog, AnnouncementVisibility.MEMBERS_AND_ABOVE);
        AnnouncementFeedEntity teamFeed = makeFeed(true, "MEMBERS", "BLOG_MEMBERS", orgX);
        // 組織 Y の告知（閲覧者は Y に所属しない）
        Long yBlog = saveBlog(false, Visibility.PUBLIC, orgY);
        AnnouncementFeedEntity yFeed = feed(AnnouncementScopeType.ORGANIZATION, orgY, AnnouncementSourceType.BLOG_POST,
                yBlog, AnnouncementVisibility.MEMBERS_AND_ABOVE);
        flushAndClear();
        Long osm = people.get("OSM");
        List<AnnouncementFeedEntity> feeds = List.of(orgFeed, teamFeedSameBlog, teamFeed, yFeed);

        Map<Long, SourceState> states = readability.classify(feeds, osm, directRoles(osm, feeds));

        assertThat(states).containsEntry(orgFeed.getId(), SourceState.FULL)
                .containsEntry(teamFeedSameBlog.getId(), SourceState.DENIED)
                .containsEntry(teamFeed.getId(), SourceState.FULL)
                .containsEntry(yFeed.getId(), SourceState.DENIED)
                .hasSize(4);
        for (AnnouncementFeedEntity feed : feeds) {
            assertThat(expectedPreview(states.get(feed.getId()))).as("告知 %d の元の判定⇔単件プレビュー", feed.getId())
                    .isEqualTo(previewState(feed, osm));
        }
    }

    // ═════════════════════ AC-1620-15 組織一覧の元の所有スコープの照合（検分 高①） ═════════════════════

    /**
     * 組織 X の告知が、X 以外の所有スコープの元（他組織 Y のブログ・個人ブログ・T1 のブログ・T1 や Y の掲示板）を指すと、
     * 単件プレビューは {@code assertScope} で 404 にする。組織一覧も同じく出さず、未読件数にも数えない（一覧⇔プレビュー）。
     * 対照の X のブログを指す告知は出る。
     */
    @Test
    @DisplayName("S AC-1620-15 組織一覧: 他組織・個人・チームのブログ、他スコープの掲示板を指す告知は一覧・未読件数に出ず、プレビューも 404（X の元を指す告知は出る）")
    void 組織一覧は元の所有スコープを照合する() throws Exception {
        Long om = people.get("OM");
        AnnouncementFeedEntity own = makeFeed(false, "PUBLIC", "BLOG_PUBLIC", orgX);
        AnnouncementFeedEntity ownThread = makeFeed(false, "PUBLIC", "BULLETIN", orgX);
        List<AnnouncementFeedEntity> foreign = List.of(
                feed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BLOG_POST,
                        saveBlog(false, Visibility.PUBLIC, orgY), AnnouncementVisibility.PUBLIC),
                makeFeed(false, "PUBLIC", "BLOG_PERSONAL", orgX),
                feed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BLOG_POST,
                        saveBlog(true, Visibility.PUBLIC, orgX), AnnouncementVisibility.PUBLIC),
                feed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BULLETIN_THREAD,
                        saveThread(com.mannschaft.app.bulletin.ScopeType.TEAM, t1, author), AnnouncementVisibility.PUBLIC),
                makeFeed(false, "PUBLIC", "BULLETIN_FOREIGN", orgX));
        flushAndClear();

        com.fasterxml.jackson.databind.JsonNode list = orgList(om);
        List<Long> ids = new ArrayList<>();
        list.path("data").forEach(item -> ids.add(item.path("id").asLong()));
        assertThat(ids).as("X の元を指す告知は出る").contains(own.getId(), ownThread.getId());
        for (AnnouncementFeedEntity feed : foreign) {
            assertThat(ids).as("他の所有スコープの元を指す告知 %d（元 %s %d）は一覧に出ない",
                    feed.getId(), feed.getSourceType(), feed.getSourceId()).doesNotContain(feed.getId());
            assertThat(previewStatus(feed, om)).as("前提: 単件プレビューは 404").isEqualTo(404);
        }
        assertThat(list.path("meta").path("unreadCount").asLong()).as("未読件数は一覧と同じ集合（X の元の 2 件）")
                .isEqualTo(2L);
    }

    /** 組織一覧の元ブログの課金の素通しは、記事の所有スコープ（組織 X）の ADMIN だけ。DEPUTY_ADMIN は LOCKED のまま。 */
    @ParameterizedTest(name = "主体={0} → {1}")
    @CsvSource({"OA, FULL", "OD, LOCKED", "OM, LOCKED"})
    @DisplayName("S AC-1620-15 組織一覧: 元ブログ課金 LOCKED の素通しは記事の所有スコープの ADMIN だけ")
    void 組織一覧の元ブログの素通しは記事の所有スコープのADMINだけ(String who, String expected) throws Exception {
        AnnouncementFeedEntity feed = makeFeed(false, "MEMBERS", "BLOG_LOCKED", orgX);
        flushAndClear();

        com.fasterxml.jackson.databind.JsonNode item = null;
        for (com.fasterxml.jackson.databind.JsonNode i : orgList(people.get(who)).path("data")) {
            if (i.path("id").asLong() == feed.getId()) {
                item = i;
            }
        }
        assertThat(item).as(who + " の一覧に告知がある").isNotNull();
        assertThat(item.path("accessState").asText()).isEqualTo(expected);
    }

    private com.fasterxml.jackson.databind.JsonNode orgList(Long viewer) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements";
        var result = mockMvc.perform(get(path).servletPath(path).param("limit", "50")
                .with(user(viewer.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as("組織一覧").isEqualTo(200);
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private int previewStatus(AnnouncementFeedEntity feed, Long viewer) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements/" + feed.getId() + "/preview";
        return mockMvc.perform(get(path).servletPath(path).with(user(viewer.toString()))).andReturn()
                .getResponse().getStatus();
    }

    // ═════════════════════ AC-1620-12 途中失敗 ═════════════════════

    @Test
    @DisplayName("S AC-1620-12 元ブログの課金の一括判定が null を返したら元がブログの告知だけを出さない（掲示板の告知・他のウィジェットは残る）")
    void 課金の一括判定がnullならブログの告知だけ出さない() {
        AnnouncementFeedEntity blogFeed = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", orgX);
        AnnouncementFeedEntity threadFeed = makeFeed(false, "MEMBERS", "BULLETIN", orgX);
        AnnouncementFeedEntity todoFeed = makeFeed(false, "MEMBERS", "TODO", orgX);
        flushAndClear();
        doReturn(null).when(previewPaymentGateService)
                .checkAccessBatchForPreview(eq("POST"), anyCollection(), any(), anyMap());

        var response = dashboardService.getOrgDashboard(people.get("OM"), orgX, "WEEK");

        List<Long> ids = response.getOrgNotices().stream().map(i -> ((Number) i.get("id")).longValue()).toList();
        assertThat(ids).doesNotContain(blogFeed.getId()).contains(threadFeed.getId(), todoFeed.getId());
        assertThat(response.getOrgUnreadThreads()).as("他のウィジェットは残る").isNotNull();
    }

    @Test
    @DisplayName("S AC-1620-12 元の判定が既知の拒否以外の例外を投げたらダッシュボードは 500（黙って空にしない）")
    void 判定の例外は500() throws Exception {
        makeFeed(false, "MEMBERS", "BLOG_MEMBERS", orgX);
        flushAndClear();
        doThrow(new IllegalStateException("S7S 注入した F00 の障害")).when(previewSourceService)
                .classifySources(anyList(), any(), anySet());

        String path = "/api/v1/dashboard/organization/" + orgXSlug;
        mockMvc.perform(get(path).servletPath(path).with(user(people.get("OM").toString())))
                .andExpect(status().isInternalServerError());
    }

    // ═════════════════════ AC-1620-13 SQL 本数 ═════════════════════
    //
    // 計測の方式（検分 中②③）: 各場面を<b>新しいスコープ・新しい閲覧者</b>で作り、告知ごとに<b>別の元</b>（本番の一意制約
    // (scope_type, scope_id, source_type, source_id) を満たす）を作る。ダッシュボード 1 回の SQL を 2 通りで数える。
    //   旧経路（対照）: DashboardService の部品を「判定をせず全件を読める扱いにする差し替え」にした本数（＝部品を通さない既存の経路。
    //                  main の実装をこの作業木で再現する代わり。部品以外の SQL は main と同じ）。
    //   新経路: 実物の部品（呼び出しを記録して実物へ委ねる）にした本数。
    // 差（新−旧）が部品の追加分。これを件数 1 と N で比べ（g3）、さらに差の SQL の多重集合が、ダッシュボードが部品に渡した
    // 引数（告知・閲覧者・直属の役割）で部品だけを呼んだときの SQL の多重集合と一致すること（g1: 部品の経路全体で役割の照会・
    // 管理者判定の追加は 0。組織分の役割の解決はダッシュボードの 1 回だけ）を主張する。最新記事・未読スレッドのウィジェットの
    // 元の数による増減は、新旧どちらにも同じく現れて差で消える。

    @AfterEach
    void restoreReadability() {
        dashboardService.setAnnouncementSourceReadability(readability);
    }

    @Test
    @DisplayName("S AC-1620-13(a)(g1)(g3) チームのダッシュボードのチーム告知（別々の元ブログ）1 件と 10 件で、部品の追加の SQL 本数が同じ")
    void a_チーム告知の件数に比例しない() {
        Measure one = measureTeam(teamScenario(1));
        Measure ten = measureTeam(teamScenario(10));
        assertSameIncrement("(a) チーム告知", one, ten, 1, 10);
    }

    @Test
    @DisplayName("S AC-1620-13(b)(g1)(g3) 組織のダッシュボードの告知（別々の元ブログ）1 件と 10 件で、部品の追加の SQL 本数が同じ")
    void b_組織告知の件数に比例しない() {
        Measure one = measureOrg(orgScenario(1, false));
        Measure ten = measureOrg(orgScenario(10, false));
        assertSameIncrement("(b) 組織告知", one, ten, 1, 10);
    }

    @Test
    @DisplayName("S AC-1620-13(g3) 未購入の記事（元ブログ課金 LOCKED）1 件と 5 件で、部品の追加の SQL 本数が同じ")
    void g3_未購入の記事の件数に比例しない() {
        Measure one = measureOrg(orgScenario(1, true));
        Measure five = measureOrg(orgScenario(5, true));
        assertSameIncrement("(g3) 未購入の記事", one, five, 1, 5);
    }

    @Test
    @DisplayName("S AC-1620-13(c)(d)(g1)(g3) チーム側の組織告知（委任だけ）: 元ブログ 1 件と 20 件、元スレッド 1 件と 20 件で、部品の追加の SQL 本数が同じ")
    void c_チーム側の組織告知の件数に比例しない() {
        Measure blogOne = measureTeam(teamOrgScenario(1, false));
        Measure blogTwenty = measureTeam(teamOrgScenario(20, false));
        assertSameIncrement("(c) 元ブログ", blogOne, blogTwenty, 1, 20);
        Measure threadOne = measureTeam(teamOrgScenario(1, true));
        Measure threadTwenty = measureTeam(teamOrgScenario(20, true));
        assertSameIncrement("(c) 元スレッド", threadOne, threadTwenty, 1, 20);
    }

    @Test
    @DisplayName("S AC-1620-13(d) 部品の単体（直属だけ／委任だけ／混在）で、件数 1 と 10 の SQL 本数（直属の役割の解決を含む）が同じ")
    void d_部品の単体は経路ごとに件数に比例しない() {
        // 直属だけ: 組織 X の MEMBER（チームに所属しない）。委任だけ: T1 の MEMBER（組織の役割なし）。
        // 混在: 組織 X の SUPPORTER 兼 T1 の MEMBER（SUPPORTERS 告知×会員限定ブログ＝直属で拒否→委任で許可）
        for (String who : List.of("OM", "T1M", "OSM")) {
            String visibility = "OSM".equals(who) ? "SUPPORTERS" : "MEMBERS";
            List<AnnouncementFeedEntity> one = List.of(makeFeed(false, visibility, "BLOG_MEMBERS", orgX));
            List<AnnouncementFeedEntity> ten = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                ten.add(makeFeed(false, visibility, "BLOG_MEMBERS", orgX));
            }
            int small = countWithRoles(one, people.get(who));
            int large = countWithRoles(ten, people.get(who));
            System.out.println("AC-1620-13(d) " + who + " 1件=" + small + " 本 / 10件=" + large + " 本");
            assertThat(large).as("%s 1件: %d 本 / 10件: %d 本", who, small, large).isEqualTo(small);
        }
    }

    @Test
    @DisplayName("S AC-1620-13(e) 組織の数 1 と 3（告知の数も独立に変える）で、部品の SQL 本数（直属の役割の解決を含む）が同じ。組織ごとに所属グループが違っても各組織のグループで照合する")
    void e_組織の数に比例しない() throws Exception {
        Long viewer = people.get("T1M");
        Long orgB = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織B", "s7s-b-" + key);
        Long orgC = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織C", "s7s-c-" + key);
        Long orgD = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織D", "s7s-d-" + key);
        UUID groupB = group(orgB, "B東");
        UUID groupBOther = group(orgB, "B西");
        UUID groupC = group(orgC, "C東");
        UUID groupD = group(orgD, "D東");
        affiliate(t1, orgB, groupB);
        affiliate(t1, orgC, groupC);
        affiliate(t1, orgD, groupD);
        em.flush();

        // 組織 1（B）で告知 3 件・組織 3（B・C・D）で告知 3 件・組織 3 で告知 6 件
        List<AnnouncementFeedEntity> oneOrg = List.of(groupFeed(orgB, groupB, false), groupFeed(orgB, groupB, false),
                groupFeed(orgB, groupB, false));
        List<AnnouncementFeedEntity> threeOrgs = List.of(groupFeed(orgB, groupB, false), groupFeed(orgC, groupC, false),
                groupFeed(orgD, groupD, false));
        List<AnnouncementFeedEntity> threeOrgsSix = new ArrayList<>(threeOrgs);
        threeOrgsSix.addAll(List.of(groupFeed(orgB, groupB, false), groupFeed(orgC, groupC, false),
                groupFeed(orgD, groupD, false)));
        int one = countWithRoles(oneOrg, viewer);
        int three = countWithRoles(threeOrgs, viewer);
        int threeSix = countWithRoles(threeOrgsSix, viewer);
        System.out.println("AC-1620-13(e) 組織1×3件=" + one + " 本 / 組織3×3件=" + three + " 本 / 組織3×6件=" + threeSix + " 本");
        assertThat(three).as("組織 1: %d 本 / 組織 3: %d 本", one, three).isEqualTo(one);
        assertThat(threeSix).as("組織 3 で告知 3 件: %d 本 / 6 件: %d 本", three, threeSix).isEqualTo(three);

        // 照合: B の別グループ宛て・C の告知が B のグループを指すもの（C での T1 のグループは C東）は不一致
        AnnouncementFeedEntity bOther = groupFeed(orgB, groupBOther, false);
        AnnouncementFeedEntity cCross = groupFeed(orgC, groupB, false);
        List<AnnouncementFeedEntity> all = new ArrayList<>(threeOrgs);
        all.addAll(List.of(bOther, cCross));
        Map<Long, SourceState> states = readability.classify(all, viewer, directRoles(viewer, all));
        threeOrgs.forEach(f -> assertThat(states).containsEntry(f.getId(), SourceState.FULL));
        assertThat(states).containsEntry(bOther.getId(), SourceState.DENIED).containsEntry(cCross.getId(), SourceState.DENIED);

        // 一括の判定（複数組織）を、同じ入力の 1 組織用の判定・単件プレビューと突き合わせる（検分 再中）
        Map<Long, ViewerRole> orgRoles = new LinkedHashMap<>();
        directRoles(viewer, all).forEach((scope, role) -> orgRoles.put(scope.scopeId(), role));
        Map<Long, OrgAnnouncementAudienceAccess.Access> across = audienceAccess.evaluateAcross(all, viewer, orgRoles);
        Map<Long, Set<Long>> pairsAcross = audienceMatcher.matchingPairsAcross(all, List.of(t1));
        Map<Long, List<AnnouncementFeedEntity>> byOrg = new LinkedHashMap<>();
        all.forEach(f -> byOrg.computeIfAbsent(f.getScopeId(), k -> new ArrayList<>()).add(f));
        for (Map.Entry<Long, List<AnnouncementFeedEntity>> e : byOrg.entrySet()) {
            Map<Long, OrgAnnouncementAudienceAccess.Access> single = audienceAccess.evaluateAll(e.getValue(), viewer);
            Map<Long, Set<Long>> pairs = audienceMatcher.matchingPairs(e.getValue(), List.of(t1));
            for (AnnouncementFeedEntity f : e.getValue()) {
                assertThat(across.get(f.getId())).as("告知 %d: evaluateAcross ⇔ 1 組織用 evaluateAll", f.getId())
                        .isEqualTo(single.get(f.getId()));
                assertThat(pairsAcross.getOrDefault(f.getId(), Set.of()))
                        .as("告知 %d: matchingPairsAcross ⇔ 1 組織用 matchingPairs", f.getId())
                        .isEqualTo(pairs.getOrDefault(f.getId(), Set.of()));
            }
        }
        for (AnnouncementFeedEntity f : all) {
            assertThat(expectedPreview(states.get(f.getId()))).as("告知 %d の元の判定⇔単件プレビュー", f.getId())
                    .isEqualTo(previewState(f, viewer));
        }
    }

    @Test
    @DisplayName("S AC-1620-13(f) 所有スコープの数 1 と 3 で、部品の SQL 本数（直属の役割の解決を含む）が同じで、告知ごとの結果が単件プレビューと一致する")
    void f_所有スコープの数に比例せずプレビューと一致する() throws Exception {
        Long osm = people.get("OSM");
        Long orgB = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織B", "s7s-fb-" + key);
        em.flush();
        // どちらも「直属で拒否→委任で許可（D9）」「直属で読める公開ブログ」「課金 LOCKED」を含める（評価の組数をそろえる）
        List<AnnouncementFeedEntity> oneScope = List.of(
                makeFeed(false, "SUPPORTERS", "BLOG_MEMBERS", orgX),
                makeFeed(false, "SUPPORTERS", "BLOG_PUBLIC", orgX),
                makeFeed(false, "SUPPORTERS", "BLOG_LOCKED", orgX));
        List<AnnouncementFeedEntity> threeScopes = List.of(
                makeFeed(false, "SUPPORTERS", "BLOG_MEMBERS", orgX),
                makeFeed(false, "SUPPORTERS", "BLOG_LOCKED", orgX),
                feed(AnnouncementScopeType.ORGANIZATION, orgY, AnnouncementSourceType.BLOG_POST,
                        saveBlog(false, Visibility.PUBLIC, orgY), AnnouncementVisibility.PUBLIC),
                feed(AnnouncementScopeType.ORGANIZATION, orgB, AnnouncementSourceType.BLOG_POST,
                        saveBlog(false, Visibility.PUBLIC, orgB), AnnouncementVisibility.PUBLIC));
        int one = countWithRoles(oneScope, osm);
        int three = countWithRoles(threeScopes, osm);
        System.out.println("AC-1620-13(f) 所有スコープ1=" + one + " 本 / 所有スコープ3=" + three + " 本");
        assertThat(three).as("所有スコープ 1: %d 本 / 3: %d 本", one, three).isEqualTo(one);

        Map<Long, SourceState> states = readability.classify(threeScopes, osm, directRoles(osm, threeScopes));
        for (AnnouncementFeedEntity feed : threeScopes) {
            assertThat(expectedPreview(states.get(feed.getId()))).as("告知 %d（%s %d）の元の判定⇔単件プレビュー",
                    feed.getId(), feed.getScopeType(), feed.getScopeId()).isEqualTo(previewState(feed, osm));
        }
    }

    // ═════════════════════ 計測 ═════════════════════

    /** 部品の差し替え: 旧経路（判定をせず全件を読める扱い）と、実物への委譲（引数を記録する）を切り替える。 */
    private final class RecordingReadability extends AnnouncementSourceReadability {
        private boolean legacy;
        private List<AnnouncementFeedEntity> lastFeeds;
        private Long lastViewer;
        private Map<ScopeKey, ViewerRole> lastRoles;
        private int calls;

        RecordingReadability() {
            super(null, null);
        }

        @Override
        public Map<Long, SourceState> classify(List<AnnouncementFeedEntity> feeds, Long viewerId,
                                               Map<ScopeKey, ViewerRole> directRoles) {
            calls++;
            lastFeeds = List.copyOf(feeds);
            lastViewer = viewerId;
            lastRoles = new java.util.HashMap<>(directRoles);
            if (!legacy) {
                return readability.classify(feeds, viewerId, directRoles);
            }
            Map<Long, SourceState> all = new LinkedHashMap<>();
            feeds.forEach(f -> all.put(f.getId(), isPreviewSource(f) ? SourceState.FULL : SourceState.NOT_APPLICABLE));
            return all;
        }
    }

    /**
     * @param legacy    旧経路（部品を通さない）の本数
     * @param current   新経路の本数
     * @param increment 新経路で増えた SQL の多重集合（新−旧）
     * @param part      ダッシュボードが部品に渡した引数で部品だけを呼んだときの SQL の多重集合
     * @param passed    部品に渡った告知の件数
     */
    private record Measure(int legacy, int current, Map<String, Long> increment, Map<String, Long> part, int passed) {
        int delta() {
            return current - legacy;
        }

        long systemAdmin() {
            return part.entrySet().stream().filter(e -> e.getKey().toUpperCase().contains("SYSTEM_ADMIN"))
                    .mapToLong(Map.Entry::getValue).sum();
        }
    }

    private record Scenario(Long scopeId, Long viewer, int size) { }

    private Measure measureTeam(Scenario s) {
        return measure(() -> dashboardService.getTeamDashboard(s.viewer(), s.scopeId(), "WEEK"), s.size());
    }

    private Measure measureOrg(Scenario s) {
        return measure(() -> dashboardService.getOrgDashboard(s.viewer(), s.scopeId(), "WEEK"), s.size());
    }

    private Measure measure(Runnable page, int expectedSize) {
        RecordingReadability recording = new RecordingReadability();
        dashboardService.setAnnouncementSourceReadability(recording);
        recording.legacy = true;
        List<String> legacySql = pageSql(page);
        recording.legacy = false;
        List<String> currentSql = pageSql(page);
        assertThat(recording.lastFeeds).as("部品に渡った件数").hasSize(expectedSize);
        flushAndClear();
        List<String> partSql;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            Map<Long, SourceState> states = readability.classify(recording.lastFeeds, recording.lastViewer,
                    recording.lastRoles);
            assertThat(states).as("部品が全件の判定を返す").hasSize(expectedSize);
            partSql = capture.capturedSqls();
        }
        Map<String, Long> increment = multiset(currentSql);
        multiset(legacySql).forEach((sql, n) -> increment.merge(sql, -n, Long::sum));
        increment.values().removeIf(n -> n == 0);
        return new Measure(legacySql.size(), currentSql.size(), increment, multiset(partSql), recording.lastFeeds.size());
    }

    /** 同じ呼び出しを 1 回して温め（役割のキャッシュ等）、2 回目の SQL を返す。 */
    private List<String> pageSql(Runnable page) {
        flushAndClear();
        page.run();
        flushAndClear();
        SqlIntentCounter.reset();
        page.run();
        return SqlIntentCounter.capturedSqls();
    }

    private static Map<String, Long> multiset(List<String> sqls) {
        Map<String, Long> counts = new java.util.TreeMap<>();
        sqls.forEach(sql -> counts.merge(sql, 1L, Long::sum));
        return counts;
    }

    private void assertSameIncrement(String label, Measure small, Measure large, int smallSize, int largeSize) {
        System.out.println("AC-1620-13 " + label + " 旧経路 " + smallSize + "件=" + small.legacy() + " 本 / " + largeSize
                + "件=" + large.legacy() + " 本、新経路 " + smallSize + "件=" + small.current() + " 本 / " + largeSize + "件="
                + large.current() + " 本、部品の追加 " + small.delta() + " 本 / " + large.delta() + " 本、うち SYSTEM_ADMIN の照会 "
                + small.systemAdmin() + " / " + large.systemAdmin());
        assertThat(small.passed()).isEqualTo(smallSize);
        assertThat(large.passed()).isEqualTo(largeSize);
        assertThat(large.delta()).as("%s 部品の追加の本数 %d件: %d 本 / %d件: %d 本（g3。旧経路との差）",
                label, smallSize, small.delta(), largeSize, large.delta()).isEqualTo(small.delta());
        for (Measure m : List.of(small, large)) {
            // g1: 新経路で増えた SQL は部品自身の判定の SQL だけ（役割の照会・管理者判定の追加は 0。直属の役割はダッシュボードの 1 回を共有）
            assertThat(m.increment()).as("%s 新経路で増えた SQL ＝ 部品だけの SQL（g1）", label).isEqualTo(m.part());
            // g2: 部品の中の SYSTEM_ADMIN の照会は既存の F00 の snapshot の分だけ（評価の組数＝最大 3 組）
            assertThat(m.systemAdmin()).as("%s F00 の内部の SYSTEM_ADMIN の照会（g2）", label).isLessThanOrEqualTo(3L);
        }
        assertThat(large.systemAdmin()).as("%s SYSTEM_ADMIN の照会は件数で増えない", label).isEqualTo(small.systemAdmin());
    }

    /** 部品だけの SQL 本数（ダッシュボードと同じく直属の役割を {@link RoleResolver#resolveViewerRolesFresh} の 1 回で解く分も含める）。 */
    private int countWithRoles(List<AnnouncementFeedEntity> feeds, Long viewer) {
        flushAndClear();
        readability.classify(feeds, viewer, directRoles(viewer, feeds));
        flushAndClear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            Map<Long, SourceState> states = readability.classify(feeds, viewer, directRoles(viewer, feeds));
            assertThat(states).as("部品に渡った件数").hasSize(feeds.size());
            return capture.totalCount();
        }
    }

    /** チームのダッシュボード: 新しいチームの MEMBER、チーム所有の別々の会員限定ブログを指すチーム告知 N 件。 */
    private Scenario teamScenario(int size) {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        Long team = TeamOrgFixtureHelper.insertTeam(em, "S7Sの計測チーム" + tag, "s7s-qt-" + tag);
        Long viewer = teamPerson("qt-" + tag, team, RoleKind.MEMBER);
        for (int i = 0; i < size; i++) {
            Long blog = blogIn(team, null, Visibility.MEMBERS_AND_ABOVE);
            feed(AnnouncementScopeType.TEAM, team, AnnouncementSourceType.BLOG_POST, blog, AnnouncementVisibility.MEMBERS_AND_ABOVE);
        }
        flushAndClear();
        return new Scenario(team, viewer, size);
    }

    /** 組織のダッシュボード: 新しい組織の MEMBER、組織所有の別々のブログ（会員限定、または未購入の CUSTOM 課金）を指す告知 N 件。 */
    private Scenario orgScenario(int size, boolean locked) {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        Long org = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの計測組織" + tag, "s7s-qo-" + tag);
        Long viewer = saveUser("qo-" + tag);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        for (int i = 0; i < size; i++) {
            Long blog = blogIn(null, org, locked ? Visibility.CUSTOM : Visibility.MEMBERS_AND_ABOVE);
            if (locked) {
                gateIn(org, blog);
            }
            feed(AnnouncementScopeType.ORGANIZATION, org, AnnouncementSourceType.BLOG_POST, blog,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE);
        }
        flushAndClear();
        return new Scenario(org, viewer, size);
    }

    /** チーム側の組織告知: 新しい組織に加盟する新しいチームの MEMBER（組織の役割なし＝委任だけ）、組織所有の別々の元 N 件。 */
    private Scenario teamOrgScenario(int size, boolean thread) {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        Long org = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの計測組織" + tag, "s7s-qto-" + tag);
        Long team = TeamOrgFixtureHelper.insertTeam(em, "S7Sの計測チーム" + tag, "s7s-qtt-" + tag);
        affiliate(team, org, null);
        Long viewer = teamPerson("qtt-" + tag, team, RoleKind.MEMBER);
        for (int i = 0; i < size; i++) {
            Long source = thread ? saveThread(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, org, author)
                    : blogIn(null, org, Visibility.MEMBERS_AND_ABOVE);
            feed(AnnouncementScopeType.ORGANIZATION, org,
                    thread ? AnnouncementSourceType.BULLETIN_THREAD : AnnouncementSourceType.BLOG_POST, source,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE);
        }
        flushAndClear();
        return new Scenario(team, viewer, size);
    }

    private Long blogIn(Long teamId, Long orgId, Visibility visibility) {
        BlogPostEntity post = BlogPostEntity.builder().authorId(author).teamId(teamId).organizationId(orgId)
                .title("S7Sの計測記事").slug("s7s-q-" + UUID.randomUUID()).body("本文").visibility(visibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG).build();
        em.persist(post);
        return post.getId();
    }

    private void gateIn(Long orgId, Long postId) {
        PaymentItemEntity item = PaymentItemEntity.builder().name("S7Sの計測の購読").organizationId(orgId)
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("POST")
                .contentId(postId).isTitleHidden(false).createdBy(author).build());
    }

    /** 元の判定に対応する単件プレビューの期待（FULL→FULL、LOCKED→LOCKED、DENIED→404）。 */
    private static String expectedPreview(SourceState state) {
        return switch (state) {
            case FULL -> "FULL";
            case LOCKED -> "LOCKED";
            default -> "404";
        };
    }

    private String previewState(AnnouncementFeedEntity feed, Long viewer) throws Exception {
        flushAndClear();
        String path = (feed.getScopeType() == AnnouncementScopeType.TEAM ? "/api/v1/teams/" : "/api/v1/organizations/")
                + feed.getScopeId() + "/announcements/" + feed.getId() + "/preview";
        var response = mockMvc.perform(get(path).servletPath(path).with(user(viewer.toString()))).andReturn().getResponse();
        if (response.getStatus() != 200) {
            return String.valueOf(response.getStatus());
        }
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("data").path("accessState").asText();
    }

    /** ダッシュボードと同じく、告知の所有スコープの役割を {@link RoleResolver#resolveViewerRolesFresh} の 1 回で解く。 */
    private Map<ScopeKey, ViewerRole> directRoles(Long viewer, List<AnnouncementFeedEntity> feeds) {
        Set<ScopeKey> scopes = new LinkedHashSet<>();
        feeds.forEach(f -> scopes.add(new ScopeKey(f.getScopeType().name(), f.getScopeId())));
        return roleResolver.resolveViewerRolesFresh(viewer, scopes);
    }

    // ═════════════════════ フィクスチャ ═════════════════════

    private AnnouncementFeedEntity makeFeed(boolean teamScope, String feedVisibility, String source, Long org) {
        AnnouncementSourceType type = AnnouncementSourceType.BLOG_POST;
        Long sourceId;
        switch (source) {
            case "BLOG_PUBLIC" -> sourceId = saveBlog(teamScope, Visibility.PUBLIC, org);
            case "BLOG_MEMBERS" -> sourceId = saveBlog(teamScope, Visibility.MEMBERS_AND_ABOVE, org);
            case "BLOG_PRIVATE" -> sourceId = saveBlog(teamScope, Visibility.PRIVATE, org);
            case "BLOG_ADMINS" -> sourceId = saveBlog(teamScope, Visibility.ADMINS_AND_ABOVE, org);
            case "BLOG_HIDDEN" -> {
                sourceId = saveBlog(teamScope, Visibility.MEMBERS_AND_ABOVE, org);
                addGate(teamScope, "POST", sourceId, true);
            }
            case "BLOG_LOCKED" -> {
                sourceId = saveBlog(teamScope, Visibility.CUSTOM, org);
                addGate(teamScope, "POST", sourceId, false);
            }
            case "BLOG_PERSONAL" -> {
                BlogPostEntity post = BlogPostEntity.builder().authorId(author).userId(author).title("S7Sの個人記事")
                        .slug("s7s-p-" + UUID.randomUUID()).body("本文").visibility(Visibility.PUBLIC)
                        .status(PostStatus.PUBLISHED).postType(PostType.BLOG).build();
                em.persist(post);
                sourceId = post.getId();
            }
            // チーム告知から組織 X の記事を指す（期待所有スコープの不一致）
            case "BLOG_OTHER_SCOPE" -> sourceId = saveBlog(false, Visibility.PUBLIC, org);
            case "BULLETIN" -> {
                type = AnnouncementSourceType.BULLETIN_THREAD;
                sourceId = saveThread(teamScope ? com.mannschaft.app.bulletin.ScopeType.TEAM
                        : com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, teamScope ? t1 : org, author);
            }
            case "BULLETIN_FOREIGN" -> {
                type = AnnouncementSourceType.BULLETIN_THREAD;
                sourceId = saveThread(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, orgY, authorY);
            }
            case "TODO" -> {
                type = AnnouncementSourceType.TODO;
                sourceId = System.nanoTime() % 1_000_000_000L;
            }
            default -> throw new IllegalArgumentException(source);
        }
        String visibility = switch (feedVisibility) {
            case "PUBLIC" -> AnnouncementVisibility.PUBLIC;
            case "SUPPORTERS" -> AnnouncementVisibility.SUPPORTERS_AND_ABOVE;
            case "MEMBERS" -> AnnouncementVisibility.MEMBERS_AND_ABOVE;
            default -> throw new IllegalArgumentException(feedVisibility);
        };
        return feed(teamScope ? AnnouncementScopeType.TEAM : AnnouncementScopeType.ORGANIZATION, teamScope ? t1 : org,
                type, sourceId, visibility);
    }

    private AnnouncementFeedEntity feed(AnnouncementScopeType scope, Long scopeId, AnnouncementSourceType type,
                                        Long sourceId, String visibility) {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(scope).scopeId(scopeId)
                .sourceType(type).sourceId(sourceId).authorId(author)
                .titleCache("S7Sの告知-" + tag).excerptCache("S7Sの要約-" + tag).visibility(visibility).build();
        em.persist(feed);
        em.flush();
        return feed;
    }

    private AnnouncementFeedEntity groupFeed(Long orgId, UUID groupId, boolean includeUnassigned) {
        Long blog = saveBlog(false, Visibility.PUBLIC, orgId);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(orgId).sourceType(AnnouncementSourceType.BLOG_POST).sourceId(blog).authorId(author)
                .titleCache("S7Sのグループ宛て").excerptCache("抜粋").visibility(AnnouncementVisibility.SUPPORTERS_AND_ABOVE)
                .targetGroupIds("[\"" + groupId + "\"]").includeUnassigned(includeUnassigned).build();
        em.persist(feed);
        em.flush();
        return feed;
    }

    private UUID group(Long orgId, String name) {
        OrgTeamGroupEntity group = OrgTeamGroupEntity.builder().organizationId(orgId).name(name + key).build();
        em.persist(group);
        return group.getId();
    }

    private Long saveBlog(boolean teamScope, Visibility visibility, Long org) {
        BlogPostEntity.BlogPostEntityBuilder builder = BlogPostEntity.builder().authorId(author)
                .title("S7Sの記事").slug("s7s-" + UUID.randomUUID()).body("S7Sの記事の本文").visibility(visibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG);
        BlogPostEntity post = (teamScope ? builder.teamId(t1) : builder.organizationId(org)).build();
        em.persist(post);
        return post.getId();
    }

    private Long saveThread(com.mannschaft.app.bulletin.ScopeType scopeType, Long scopeId, Long writer) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(scopeType).scopeId(scopeId)
                .authorId(writer).title("S7Sの掲示板").body("S7Sの掲示板の本文").build();
        em.persist(thread);
        return thread.getId();
    }

    private void addGate(boolean teamScope, String contentType, Long contentId, boolean titleHidden) {
        PaymentItemEntity.PaymentItemEntityBuilder builder = PaymentItemEntity.builder().name("S7Sの本文購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100));
        PaymentItemEntity item = (teamScope ? builder.teamId(t1) : builder.organizationId(orgX)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType(contentType)
                .contentId(contentId).isTitleHidden(titleHidden).createdBy(author).build());
    }

    private void affiliate(Long teamId, Long orgId, UUID groupId) {
        em.persist(TeamOrgMembershipEntity.builder().teamId(teamId).organizationId(orgId)
                .status(TeamOrgMembershipEntity.Status.ACTIVE).groupId(groupId)
                .invitedAt(LocalDateTime.now().minusDays(2)).respondedAt(LocalDateTime.now().minusDays(1)).build());
    }

    private Long teamPerson(String name, Long teamId, RoleKind kind) {
        Long id = saveUser(name + "-" + key);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId, kind);
        return id;
    }

    private Long orgPerson(String name, RoleKind kind) {
        Long id = saveUser(name + "-" + key);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgX, kind);
        return id;
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "@s7s-readability.example.com")
                .lastName("試練").firstName("利用者").displayName(name).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }
}
