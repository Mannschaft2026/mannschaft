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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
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

    @TestBean(name = "wallClock", methodName = "fixedWallClock")
    private Clock wallClock;

    static Clock fixedWallClock() {
        return Clock.fixed(Instant.parse("2026-10-04T03:00:00Z"), ZoneId.of("Asia/Tokyo"));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private DashboardService dashboardService;
    @Autowired private AnnouncementSourceReadability readability;
    @Autowired private RoleResolver roleResolver;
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
    void 所有スコープの混在() {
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

    @Test
    @DisplayName("S AC-1620-13(a)(g3) チームのダッシュボードのチーム告知 1 件と 10 件で SQL 本数差 0（部品だけの本数も差 0）")
    void a_チーム告知の件数に比例しない() {
        Long viewer = people.get("T1M");
        Sources src = sources(true, orgX);
        List<AnnouncementFeedEntity> feeds = new ArrayList<>(src.oneOfEach(AnnouncementScopeType.TEAM, t1));
        int small = countTeamDashboard(viewer, "a1");
        int smallPart = countClassify(feeds, viewer, feeds.size());
        feeds.addAll(src.more(AnnouncementScopeType.TEAM, t1, 10 - feeds.size()));
        int large = countTeamDashboard(viewer, "a10");
        int largePart = countClassify(feeds, viewer, 10);

        assertThat(large).as("少: %d 本 / 10件: %d 本", small, large).isEqualTo(small);
        assertThat(largePart).as("部品 少: %d 本 / 10件: %d 本", smallPart, largePart).isEqualTo(smallPart);
    }

    @Test
    @DisplayName("S AC-1620-13(b) 組織のダッシュボードの告知 1 件と 10 件で SQL 本数差 0（部品だけの本数も差 0）")
    void b_組織告知の件数に比例しない() {
        Long viewer = people.get("OM");
        Sources src = sources(false, orgX);
        List<AnnouncementFeedEntity> feeds = new ArrayList<>(src.oneOfEach(AnnouncementScopeType.ORGANIZATION, orgX));
        int small = countOrgDashboard(viewer, "b1");
        int smallPart = countClassify(feeds, viewer, feeds.size());
        feeds.addAll(src.more(AnnouncementScopeType.ORGANIZATION, orgX, 10 - feeds.size()));
        int large = countOrgDashboard(viewer, "b10");
        int largePart = countClassify(feeds, viewer, 10);

        assertThat(large).as("少: %d 本 / 10件: %d 本", small, large).isEqualTo(small);
        assertThat(largePart).as("部品 少: %d 本 / 10件: %d 本", smallPart, largePart).isEqualTo(smallPart);
    }

    @Test
    @DisplayName("S AC-1620-13(c)(d) チーム側の組織告知 1 件と 20 件（直属だけ／委任だけ／混在）で SQL 本数差 0")
    void c_チーム側の組織告知の件数に比例しない() {
        // T1M（組織の役割なし＝委任だけ）、OSM（組織 SUPPORTER＝直属で拒否→委任で許可の混在）
        Sources src = sources(false, orgX);
        List<AnnouncementFeedEntity> feeds = new ArrayList<>(src.oneOfEach(AnnouncementScopeType.ORGANIZATION, orgX));
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (String who : List.of("T1M", "OSM")) {
            counts.put(who, new int[] {countTeamDashboard(people.get(who), "c1-" + who),
                    countClassify(feeds, people.get(who), feeds.size()), 0, 0});
        }
        // 直属だけ（組織 MEMBER。チームに所属しない）
        Long om = people.get("OM");
        int directSmall = countClassify(feeds, om, feeds.size());
        feeds.addAll(src.more(AnnouncementScopeType.ORGANIZATION, orgX, 20 - feeds.size()));
        for (String who : List.of("T1M", "OSM")) {
            int[] c = counts.get(who);
            c[2] = countTeamDashboard(people.get(who), "c20-" + who);
            c[3] = countClassify(feeds, people.get(who), 20);
            assertThat(c[2]).as("%s 少: %d 本 / 20件: %d 本", who, c[0], c[2]).isEqualTo(c[0]);
            assertThat(c[3]).as("%s 部品 少: %d 本 / 20件: %d 本", who, c[1], c[3]).isEqualTo(c[1]);
        }
        assertThat(countClassify(feeds, om, 20)).as("直属だけ 部品の本数").isEqualTo(directSmall);
    }

    @Test
    @DisplayName("S AC-1620-13(e) 組織の数 1 と 3 で部品の SQL 本数差 0。同じチームが組織ごとに別グループに属しても、各組織のグループで照合する")
    void e_組織の数に比例しない() {
        Long viewer = people.get("T1M");
        Long orgB = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織B", "s7s-b-" + key);
        Long orgC = TeamOrgFixtureHelper.insertOrganization(em, "S7Sの組織C", "s7s-c-" + key);
        UUID groupX = group(orgX, "X東");
        UUID groupB = group(orgB, "B東");
        UUID groupBOther = group(orgB, "B西");
        UUID groupC = group(orgC, "C東");
        affiliate(t1, orgB, groupB);
        affiliate(t1, orgC, groupC);
        em.flush();

        // 組織 1: 全チーム宛て＋グループ宛て（T1 は X で未分類なので「未分類を含む」で一致）
        AnnouncementFeedEntity xFeed = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", orgX);
        AnnouncementFeedEntity xGroup = groupFeed(orgX, groupX, true);
        int one = countClassify(List.of(xFeed, xGroup), viewer, 2);

        // B: T1 のグループ宛て（一致）／B の別グループ宛て（不一致）。C: C で T1 が属するグループ宛て（一致）
        AnnouncementFeedEntity bMatch = groupFeed(orgB, groupB, false);
        AnnouncementFeedEntity bOther = groupFeed(orgB, groupBOther, false);
        // C の告知が B のグループを指しても、C での T1 のグループ（C東）とは一致しない
        AnnouncementFeedEntity cCross = groupFeed(orgC, groupB, false);
        AnnouncementFeedEntity cMatch = groupFeed(orgC, groupC, false);
        List<AnnouncementFeedEntity> three = List.of(xFeed, xGroup, bMatch, bOther, cCross, cMatch);
        int threeCount = countClassify(three, viewer, three.size());

        Map<Long, SourceState> states = readability.classify(three, viewer, directRoles(viewer, three));
        assertThat(states).containsEntry(xFeed.getId(), SourceState.FULL)
                .containsEntry(xGroup.getId(), SourceState.FULL)
                .containsEntry(bMatch.getId(), SourceState.FULL)
                .containsEntry(bOther.getId(), SourceState.DENIED)
                .containsEntry(cCross.getId(), SourceState.DENIED)
                .containsEntry(cMatch.getId(), SourceState.FULL);
        assertThat(threeCount).as("組織 1: %d 本 / 組織 3: %d 本", one, threeCount).isEqualTo(one);
    }

    @Test
    @DisplayName("S AC-1620-13(g1)(g2) 部品の SQL の SYSTEM_ADMIN の照会は F00 の内部の定数本だけで、評価の組数（直属＋委任 MEMBER＋委任 SUPPORTER）が同じなら件数に依らない")
    void g_管理者判定の照会が増えず評価の組数で定数() {
        Long osm = people.get("OSM");
        Long t1s = people.get("T1S");
        Sources src = sources(false, orgX);
        List<AnnouncementFeedEntity> feeds = new ArrayList<>(src.oneOfEach(AnnouncementScopeType.ORGANIZATION, orgX));
        int oneSet = countClassify(feeds, osm, feeds.size());
        int oneSetAdmin = systemAdminQueries(feeds, osm);
        int supporterSmall = countClassify(feeds, t1s, feeds.size());
        feeds.addAll(src.more(AnnouncementScopeType.ORGANIZATION, orgX, 6));
        int moreFeeds = countClassify(feeds, osm, feeds.size());
        int supporterLarge = countClassify(feeds, t1s, feeds.size());

        assertThat(moreFeeds).as("混在（直属＋委任 MEMBER）: 件数に依らない").isEqualTo(oneSet);
        assertThat(supporterLarge).as("委任 SUPPORTER: 件数に依らない").isEqualTo(supporterSmall);
        assertThat(systemAdminQueries(feeds, osm)).as("SYSTEM_ADMIN の照会（F00 の内部）が件数で増えない")
                .isEqualTo(oneSetAdmin);
    }

    // ═════════════════════ 計測 ═════════════════════

    private int countTeamDashboard(Long viewer, String label) {
        flushAndClear();
        dashboardService.getTeamDashboard(viewer, t1, "WEEK");
        flushAndClear();
        SqlIntentCounter.reset();
        dashboardService.getTeamDashboard(viewer, t1, "WEEK");
        System.out.println("AC-1620-13 PAGE " + label + " = " + SqlIntentCounter.totalCount() + " 本");
        return SqlIntentCounter.totalCount();
    }

    private int countOrgDashboard(Long viewer, String label) {
        flushAndClear();
        dashboardService.getOrgDashboard(viewer, orgX, "WEEK");
        flushAndClear();
        SqlIntentCounter.reset();
        dashboardService.getOrgDashboard(viewer, orgX, "WEEK");
        System.out.println("AC-1620-13 PAGE " + label + " = " + SqlIntentCounter.totalCount() + " 本");
        return SqlIntentCounter.totalCount();
    }

    private int systemAdminQueries(List<AnnouncementFeedEntity> feeds, Long viewer) {
        flushAndClear();
        Map<ScopeKey, ViewerRole> roles = directRoles(viewer, feeds);
        flushAndClear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            readability.classify(feeds, viewer, roles);
            return (int) capture.capturedSqls().stream().filter(sql -> sql.toUpperCase().contains("SYSTEM_ADMIN")).count();
        }
    }

    /**
     * 件数を変える計測の元コンテンツ。ダッシュボードの他のウィジェット（最新記事・未読スレッド）の本数が元の数で変わらないよう、
     * 元は最初に種類ごとに 1 件ずつ作り、告知を増やすときは同じ元を指す告知を足す（判定の経路の種類は少ない側と同じ）。
     */
    private Sources sources(boolean teamScope, Long org) {
        return new Sources(saveBlog(teamScope, Visibility.MEMBERS_AND_ABOVE, org),
                lockedBlog(teamScope, org),
                saveThread(teamScope ? com.mannschaft.app.bulletin.ScopeType.TEAM
                        : com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, teamScope ? t1 : org, author));
    }

    private Long lockedBlog(boolean teamScope, Long org) {
        Long id = saveBlog(teamScope, Visibility.CUSTOM, org);
        addGate(teamScope, "POST", id, false);
        return id;
    }

    private final class Sources {
        private final Long blog;
        private final Long lockedBlog;
        private final Long thread;

        Sources(Long blog, Long lockedBlog, Long thread) {
            this.blog = blog;
            this.lockedBlog = lockedBlog;
            this.thread = thread;
        }

        /** 元ブログ（読める）・元ブログ（課金 LOCKED）・元スレッドを指す告知を 1 件ずつ。 */
        List<AnnouncementFeedEntity> oneOfEach(AnnouncementScopeType scope, Long scopeId) {
            return more(scope, scopeId, 3);
        }

        List<AnnouncementFeedEntity> more(AnnouncementScopeType scope, Long scopeId, int count) {
            List<AnnouncementFeedEntity> made = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                AnnouncementSourceType type = i % 3 == 2 ? AnnouncementSourceType.BULLETIN_THREAD
                        : AnnouncementSourceType.BLOG_POST;
                Long source = switch (i % 3) {
                    case 0 -> blog;
                    case 1 -> lockedBlog;
                    default -> thread;
                };
                made.add(feed(scope, scopeId, type, source, AnnouncementVisibility.SUPPORTERS_AND_ABOVE));
            }
            return made;
        }
    }

    /** 部品 1 回の SQL 本数（直属の役割の照会は除く）。部品に {@code expectedSize} 件が渡り、全件の判定が返ったことも主張する。 */
    private int countClassify(List<AnnouncementFeedEntity> feeds, Long viewer, int expectedSize) {
        flushAndClear();
        Map<ScopeKey, ViewerRole> roles = directRoles(viewer, feeds);
        readability.classify(feeds, viewer, roles);
        flushAndClear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            Map<Long, SourceState> states = readability.classify(feeds, viewer, roles);
            assertThat(states).as("部品に渡った件数").hasSize(expectedSize);
            System.out.println("AC-1620-13 PART 件数=" + expectedSize + " = " + capture.totalCount() + " 本");
            return capture.totalCount();
        }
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
