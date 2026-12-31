package com.mannschaft.app.social.announcement;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * CMP-261231-1620 AC-1620-13(g1)(g2) を<b>呼び出し回数</b>で立証する（検分 再・中。{@code OrgAnnouncementReadBatchIT} の
 * spy による検証と同じ形）。1 回のダッシュボード表示で次を数える。
 *
 * <ul>
 *   <li>役割の解決（{@link RoleResolver#resolveViewerRolesFresh}・{@code resolveViewerRoleForPreview}・{@code resolveViewerRole}）、
 *       管理者判定（{@link AccessControlService#isSystemAdmin}・{@code getRoleName}）、F00 の snapshot
 *       （{@link MembershipBatchQueryService#snapshotForUser}）の呼び出しを、呼び出し時のスタックで<b>部品の経路</b>
 *       （スタックに {@link AnnouncementSourceReadability} がある）とそれ以外に分ける。</li>
 *   <li>SYSTEM_ADMIN の照会（{@code existsSystemAdminByUserId} の SQL）は、SQL の発行時のスタックで、<b>F00 の内部</b>
 *       （スタックに {@code MembershipBatchQueryService#snapshotForUser} がある）とそれ以外に分ける。</li>
 * </ul>
 *
 * <p>期待: (1) 組織の役割の解決（組織のスコープを含む {@code resolveViewerRolesFresh}、または組織の
 * {@code resolveViewerRoleForPreview}）は表示 1 回につき 1 回で、呼び元は DashboardService（部品の経路には無い）。
 * (2) 元の F00・課金の判定（{@link AnnouncementPreviewSourceService#classifySources} の下）からの役割の解決・管理者判定は 0 回。
 * 部品の経路の役割の解決は、宛先チームの委任資格 Qa のためのチームの役割の一括の 1 回だけ（プレビューの委任と同じ。組織の役割は
 * 含まない）。F00 の snapshot は元の種別ごとに評価の組数（最大 3 組）以内で、部品の経路の SYSTEM_ADMIN の照会はすべてその中、
 * 本数は snapshot の数と同じ。(4) 告知の課金と元の判定の合成（{@code DashboardService#filterAnnouncementGated}）の下では、
 * 新旧どちらの経路でも getRoleName・isSystemAdmin・役割の解決・F00 の snapshot の外の SYSTEM_ADMIN の照会が絶対に 0 回
 * （新旧の比較だけでは両方に同じだけ増える追加を見逃すため。空振りしないよう、その下で課金の一括判定と SQL が記録されたことも確かめる）。(3) 部品の経路の外の呼び出し回数は、部品を判定なしに差し替えた旧経路と
 * 新経路で同じ（DashboardService 側に新しい課金の管理者判定・余分な役割の解決を足していない）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1620 S 元の判定の経路の役割解決・管理者判定の呼び出し回数")
class DashboardAnnouncementSourceCallCountIT extends AbstractMySqlIntegrationTest {

    private static final String COMPONENT = AnnouncementSourceReadability.class.getName();
    private static final String SNAPSHOT_OWNER = MembershipBatchQueryService.class.getName();
    /** 告知自身の課金と元の判定を合成する DashboardService の私的メソッド（スタックの 1 フレーム）。 */
    private static final String FILTER_GATED = DashboardService.class.getName() + "#filterAnnouncementGated";

    @MockitoSpyBean private RoleResolver roleResolver;
    @MockitoSpyBean private AccessControlService accessControlService;
    @MockitoSpyBean private MembershipBatchQueryService membershipBatchQueryService;
    @MockitoSpyBean private com.mannschaft.app.payment.service.PaymentGateService paymentGateService;

    @Autowired private DashboardService dashboardService;
    @Autowired private AnnouncementSourceReadability readability;
    @PersistenceContext private EntityManager em;

    private final List<Call> calls = java.util.Collections.synchronizedList(new ArrayList<>());
    private String key;
    private Long orgX;
    private Long t1;
    private Long author;

    /** 1 回の呼び出し（メソッド名と呼び出し時のスタックのクラス・メソッド）。 */
    private record Call(String method, List<String> stack, List<Object> args) {
        boolean through(String className) {
            return stack.stream().anyMatch(frame -> frame.startsWith(className + "#"));
        }

        boolean throughMethod(String classAndMethod) {
            return stack.contains(classAndMethod);
        }

        /** 組織の役割の解決か（resolveViewerRolesFresh に組織のスコープを含む、または resolveViewerRoleForPreview の組織）。 */
        boolean resolvesOrgRole() {
            if (method.equals("resolveViewerRolesFresh")) {
                return ((java.util.Collection<?>) args.get(1)).stream()
                        .anyMatch(scope -> "ORGANIZATION".equals(((ScopeKey) scope).scopeType()));
            }
            return method.equals("resolveViewerRoleForPreview") && "ORGANIZATION".equals(args.get(1));
        }
    }

    private static List<String> currentStack() {
        return Arrays.stream(Thread.currentThread().getStackTrace())
                .map(e -> e.getClassName() + "#" + e.getMethodName()).toList();
    }

    private Answer<Object> record(String method) {
        return invocation -> {
            calls.add(new Call(method, currentStack(), Arrays.asList(invocation.getArguments())));
            return invocation.callRealMethod();
        };
    }

    @BeforeEach
    void setUp() {
        doAnswer(record("resolveViewerRolesFresh")).when(roleResolver).resolveViewerRolesFresh(any(), any());
        doAnswer(record("resolveViewerRoleForPreview")).when(roleResolver).resolveViewerRoleForPreview(any(), any(), any());
        doAnswer(record("isSystemAdmin")).when(accessControlService).isSystemAdmin(any());
        doAnswer(record("getRoleName")).when(accessControlService).getRoleName(any(), any(), any());
        doAnswer(record("snapshotForUser")).when(membershipBatchQueryService).snapshotForUser(any(), any(), any(), any());
        doAnswer(record("checkAccessBatch")).when(paymentGateService).checkAccessBatch(
                any(), org.mockito.ArgumentMatchers.anyCollection(), any(), org.mockito.ArgumentMatchers.anyMap());

        key = UUID.randomUUID().toString().substring(0, 8);
        orgX = TeamOrgFixtureHelper.insertOrganization(em, "S7Cの組織X", "s7c-x-" + key);
        t1 = TeamOrgFixtureHelper.insertTeam(em, "S7CのT1", "s7c-t1-" + key);
        em.persist(TeamOrgMembershipEntity.builder().teamId(t1).organizationId(orgX)
                .status(TeamOrgMembershipEntity.Status.ACTIVE)
                .invitedAt(LocalDateTime.now().minusDays(2)).respondedAt(LocalDateTime.now().minusDays(1)).build());
        author = saveUser("author-" + key);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, author, "ADMIN", null, orgX);
        em.flush();
    }

    @AfterEach
    void restore() {
        dashboardService.setAnnouncementSourceReadability(readability);
    }

    @Test
    @DisplayName("S AC-1620-13(g1)(g2) チームのダッシュボード（組織 SUPPORTER 兼 T1 MEMBER。直属・委任・課金 LOCKED・掲示板・チーム告知の混在）")
    void チームのダッシュボード() {
        Long osm = saveUser("osm-" + key);
        MembershipTestHelper.insertMembership(em, osm, ScopeType.TEAM, t1, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, osm, ScopeType.ORGANIZATION, orgX, RoleKind.SUPPORTER);
        orgFeed(blog(null, orgX, Visibility.MEMBERS_AND_ABOVE), AnnouncementVisibility.SUPPORTERS_AND_ABOVE);
        orgFeed(blog(null, orgX, Visibility.PUBLIC), AnnouncementVisibility.SUPPORTERS_AND_ABOVE);
        orgFeed(lockedBlog(orgX), AnnouncementVisibility.SUPPORTERS_AND_ABOVE);
        orgThreadFeed();
        teamFeed(blog(t1, null, Visibility.MEMBERS_AND_ABOVE));
        flushAndClear();

        verifyCalls(() -> dashboardService.getTeamDashboard(osm, t1, "WEEK"), 5);
    }

    @Test
    @DisplayName("S AC-1620-13(g1)(g2) 組織のダッシュボード（組織 ADMIN。元ブログ課金 LOCKED の素通しを含む）")
    void 組織のダッシュボード() {
        Long oa = saveUser("oa-" + key);
        MembershipTestHelper.insertMembership(em, oa, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, oa, "ADMIN", null, orgX);
        orgFeed(lockedBlog(orgX), AnnouncementVisibility.MEMBERS_AND_ABOVE);
        orgFeed(blog(null, orgX, Visibility.MEMBERS_AND_ABOVE), AnnouncementVisibility.MEMBERS_AND_ABOVE);
        orgThreadFeed();
        flushAndClear();

        verifyCalls(() -> dashboardService.getOrgDashboard(oa, orgX, "WEEK"), 3);
    }

    private void verifyCalls(Runnable page, int expectedFeeds) {
        // 旧経路（部品を判定なしに差し替え）
        LegacyReadability legacy = new LegacyReadability();
        dashboardService.setAnnouncementSourceReadability(legacy);
        Observed before = observe(page);
        // 新経路（実物の部品）
        dashboardService.setAnnouncementSourceReadability(readability);
        Observed after = observe(page);
        System.out.println("AC-1620-13(g1) 旧経路=" + before.summary() + " / 新経路=" + after.summary());

        List<Call> componentCalls = after.calls().stream().filter(c -> c.through(COMPONENT)).toList();
        // (2a) 新しい課金・F00 の判定（AnnouncementPreviewSourceService#classifySources の下）からは、役割の解決・管理者判定を呼ばない
        //      （元ブログの課金の素通しは DashboardService から受け取った所有スコープの役割だけで決める）
        assertThat(componentCalls.stream().filter(c -> c.through(AnnouncementPreviewSourceService.class.getName()))
                .map(Call::method).filter(m -> !m.equals("snapshotForUser")).toList())
                .as("元の F00・課金の判定からの役割の解決・isSystemAdmin・getRoleName").isEmpty();
        // (2b) 部品の経路の役割の解決は、宛先チームの委任資格 Qa のためのチームの役割の一括の 1 回だけ（プレビューの委任と同じ）。
        //      組織の役割は解かない（DashboardService の 1 回を受け取る）。管理者判定は 0 回
        List<Call> componentRoleCalls = componentCalls.stream()
                .filter(c -> !c.method().equals("snapshotForUser")).toList();
        assertThat(componentRoleCalls).as("部品の経路の役割の解決").allSatisfy(c -> {
            assertThat(c.method()).isEqualTo("resolveViewerRolesFresh");
            assertThat(c.resolvesOrgRole()).as("組織の役割は解かない").isFalse();
            assertThat(c.through(OrgAnnouncementAudienceAccess.class.getName())).as("宛先の委任資格の判定から").isTrue();
        });
        assertThat(componentRoleCalls).as("宛先チームの役割の一括の解決は最大 1 回").hasSizeLessThanOrEqualTo(1);
        // (2c) F00 の snapshot: 元の種別（Resolver）ごとに評価の組数（直属 1 組＋委任役割ごと 1 組＝最大 3 組）以内
        Map<String, Long> snapshotsByResolver = componentCalls.stream()
                .filter(c -> c.method().equals("snapshotForUser"))
                .collect(Collectors.groupingBy(DashboardAnnouncementSourceCallCountIT::resolverOf, Collectors.counting()));
        System.out.println("AC-1620-13(g2) 部品の経路の snapshot（Resolver 別）=" + snapshotsByResolver);
        assertThat(snapshotsByResolver).as("部品の経路の F00 の snapshot").isNotEmpty().doesNotContainKey("不明");
        assertThat(snapshotsByResolver.getOrDefault(ROLE_SNAPSHOT, 0L)).as("役割の解決の内側の snapshot＝役割の解決の回数")
                .isEqualTo(componentRoleCalls.size());
        assertThat(snapshotsByResolver.entrySet().stream().filter(e -> !e.getKey().equals(ROLE_SNAPSHOT))
                .map(Map.Entry::getValue).toList())
                .as("元の種別ごとの F00 の snapshot は評価の組数（最大 3 組）以内").isNotEmpty().allMatch(n -> n >= 1 && n <= 3);
        long componentSnapshots = snapshotsByResolver.values().stream().mapToLong(Long::longValue).sum();
        // SYSTEM_ADMIN の照会: 部品の経路のものはすべて F00 の snapshot の中で、本数は snapshot の数と同じ
        List<List<String>> componentSysAdmin = after.sysAdminSqlStacks().stream()
                .filter(stack -> stack.stream().anyMatch(f -> f.startsWith(COMPONENT + "#"))).toList();
        assertThat(componentSysAdmin).as("部品の経路の SYSTEM_ADMIN の照会は F00 の snapshot の中だけ")
                .allMatch(stack -> stack.contains(SNAPSHOT_OWNER + "#snapshotForUser"));
        assertThat((long) componentSysAdmin.size()).as("部品の経路の SYSTEM_ADMIN の照会の本数＝snapshot の数")
                .isEqualTo(componentSnapshots);

        // (1) 組織の役割の解決は表示 1 回につき 1 回（DashboardService から。部品の経路には無い）
        List<Call> orgRoleCalls = after.calls().stream().filter(Call::resolvesOrgRole).toList();
        assertThat(orgRoleCalls).as("組織の役割の解決は表示 1 回につき 1 回").hasSize(1);
        assertThat(orgRoleCalls.get(0).through(DashboardService.class.getName())).as("呼び元は DashboardService").isTrue();
        assertThat(orgRoleCalls.get(0).through(COMPONENT)).as("部品の経路ではない").isFalse();

        // (4) 告知の課金と元の判定の合成（DashboardService#filterAnnouncementGated）の下では、新旧どちらの経路でも
        //     管理者判定・役割の解決・直接の SYSTEM_ADMIN の照会を一切しない（所有スコープの役割は上で 1 回解いたものを使う）。
        //     新旧の比較では両方に同じだけ増える追加を見逃すため、絶対の 0 回で確かめる（検分 再3・中）
        assertNothingUnderFilterGated(before, "旧経路");
        assertNothingUnderFilterGated(after, "新経路");

        // (3) 部品の経路の外の呼び出し回数は旧経路と同じ
        assertThat(countsOutside(after.calls())).as("部品の経路の外の呼び出し回数（新経路＝旧経路）")
                .isEqualTo(countsOutside(before.calls()));
        assertThat(after.sysAdminSqlStacks().size() - componentSysAdmin.size())
                .as("部品の経路の外の SYSTEM_ADMIN の照会（新経路＝旧経路）").isEqualTo(before.sysAdminSqlStacks().size());
        assertThat(after.cachedRoleCalls()).as("キャッシュ付きの resolveViewerRole（新経路＝旧経路）")
                .isEqualTo(before.cachedRoleCalls());
        assertThat(legacy.passed).as("部品に渡った件数").isEqualTo(expectedFeeds);
    }

    private static void assertNothingUnderFilterGated(Observed observed, String label) {
        // 空振りしないこと: filterAnnouncementGated が実際に通り、その下で課金の一括判定と SQL が記録されている
        List<Call> gateCalls = observed.calls().stream()
                .filter(c -> c.method().equals("checkAccessBatch") && c.throughMethod(FILTER_GATED)).toList();
        assertThat(gateCalls).as("%s: filterAnnouncementGated の下の課金の一括判定（スタックに現れること）", label).isNotEmpty();
        List<SqlAt> gatedSqls = observed.sqls().stream().filter(q -> q.stack().contains(FILTER_GATED)).toList();
        assertThat(gatedSqls).as("%s: filterAnnouncementGated の下の SQL（同じスレッドで記録できていること）", label).isNotEmpty();
        System.out.println("AC-1620-13(g1) " + label + " filterAnnouncementGated の下: 課金の一括判定=" + gateCalls.size()
                + " SQL=" + gatedSqls.size());

        List<Call> roleOrAdmin = observed.calls().stream()
                .filter(c -> c.throughMethod(FILTER_GATED))
                .filter(c -> List.of("getRoleName", "isSystemAdmin", "resolveViewerRolesFresh",
                        "resolveViewerRoleForPreview").contains(c.method()))
                .toList();
        assertThat(roleOrAdmin.stream().map(Call::method).toList())
                .as("%s: filterAnnouncementGated の下の getRoleName・isSystemAdmin・役割の解決", label).isEmpty();
        List<SqlAt> directSysAdmin = gatedSqls.stream().filter(SqlAt::systemAdmin)
                .filter(q -> !q.stack().contains(SNAPSHOT_OWNER + "#snapshotForUser")).toList();
        assertThat(directSysAdmin.stream().map(SqlAt::sql).toList())
                .as("%s: filterAnnouncementGated の下で F00 の snapshot の外の SYSTEM_ADMIN の照会", label).isEmpty();
    }

    /** 宛先チームの役割の一括の解決（RoleResolver#resolveViewerRolesFresh）が内部で取る snapshot の分類名。 */
    private static final String ROLE_SNAPSHOT = "宛先チームの役割の解決";

    /** snapshot を求めた元（役割の解決の内側か、元の種別の cms・bulletin のどちらの入口か）。 */
    private static String resolverOf(Call call) {
        if (call.through(RoleResolver.class.getName())) {
            return ROLE_SNAPSHOT;
        }
        if (call.through("com.mannschaft.app.cms.service.BlogPostPreviewService")) {
            return "ブログ";
        }
        if (call.through("com.mannschaft.app.bulletin.service.BulletinReadFacade")) {
            return "掲示板";
        }
        return "不明";
    }

    /** 発行された SQL と発行時のスタック。 */
    private record SqlAt(String sql, List<String> stack) {
        boolean systemAdmin() {
            return sql.toUpperCase().contains("SYSTEM_ADMIN");
        }
    }

    private record Observed(List<Call> calls, List<List<String>> sysAdminSqlStacks, long cachedRoleCalls,
                            List<SqlAt> sqls) {
        String summary() {
            return calls.stream().collect(Collectors.groupingBy(
                    c -> c.method() + (c.through(COMPONENT) ? "(部品)" : ""), java.util.TreeMap::new, Collectors.counting()))
                    + " SYSTEM_ADMIN照会=" + sysAdminSqlStacks.size() + " resolveViewerRole=" + cachedRoleCalls;
        }
    }

    /** 温めの 1 回のあと、2 回目の呼び出し・SQL を記録する。 */
    private Observed observe(Runnable page) {
        flushAndClear();
        page.run();
        flushAndClear();
        calls.clear();
        long cachedBefore = cachedRoleInvocations();
        List<SqlAt> sqls = new ArrayList<>();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> sqls.add(new SqlAt(sql, currentStack())))) {
            page.run();
        }
        List<List<String>> sysAdmin = sqls.stream().filter(SqlAt::systemAdmin).map(SqlAt::stack).toList();
        return new Observed(List.copyOf(calls), sysAdmin, cachedRoleInvocations() - cachedBefore, List.copyOf(sqls));
    }

    private long cachedRoleInvocations() {
        return org.mockito.Mockito.mockingDetails(roleResolver).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("resolveViewerRole")).count();
    }

    private static Map<String, Long> countsOutside(List<Call> calls) {
        Map<String, Long> counts = new java.util.TreeMap<>();
        calls.stream().filter(c -> !c.through(COMPONENT)).forEach(c -> counts.merge(c.method(), 1L, Long::sum));
        return counts;
    }

    /** 旧経路: 判定をせず全件を読める扱いにする（部品を通さない既存の経路の対照）。 */
    private static final class LegacyReadability extends AnnouncementSourceReadability {
        private int passed;

        LegacyReadability() {
            super(null, null);
        }

        @Override
        public Map<Long, SourceState> classify(List<AnnouncementFeedEntity> feeds, Long viewerId,
                                               Map<ScopeKey, ViewerRole> directRoles) {
            passed = feeds.size();
            Map<Long, SourceState> all = new LinkedHashMap<>();
            feeds.forEach(f -> all.put(f.getId(), isPreviewSource(f) ? SourceState.FULL : SourceState.NOT_APPLICABLE));
            return all;
        }
    }

    // ═════════════════════ フィクスチャ ═════════════════════

    private Long blog(Long teamId, Long orgId, Visibility visibility) {
        BlogPostEntity post = BlogPostEntity.builder().authorId(author).teamId(teamId).organizationId(orgId)
                .title("S7Cの記事").slug("s7c-" + UUID.randomUUID()).body("本文").visibility(visibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG).build();
        em.persist(post);
        return post.getId();
    }

    private Long lockedBlog(Long orgId) {
        Long id = blog(null, orgId, Visibility.CUSTOM);
        PaymentItemEntity item = PaymentItemEntity.builder().name("S7Cの購読").organizationId(orgId)
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("POST")
                .contentId(id).isTitleHidden(false).createdBy(author).build());
        return id;
    }

    private void orgFeed(Long blogId, String visibility) {
        persistFeed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BLOG_POST, blogId, visibility);
    }

    private void orgThreadFeed() {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgX)
                .authorId(author).title("S7Cの掲示板").body("本文").build();
        em.persist(thread);
        persistFeed(AnnouncementScopeType.ORGANIZATION, orgX, AnnouncementSourceType.BULLETIN_THREAD, thread.getId(),
                AnnouncementVisibility.SUPPORTERS_AND_ABOVE);
    }

    private void teamFeed(Long blogId) {
        persistFeed(AnnouncementScopeType.TEAM, t1, AnnouncementSourceType.BLOG_POST, blogId,
                AnnouncementVisibility.MEMBERS_AND_ABOVE);
    }

    private void persistFeed(AnnouncementScopeType scope, Long scopeId, AnnouncementSourceType type, Long sourceId,
                             String visibility) {
        String tag = UUID.randomUUID().toString().substring(0, 6);
        em.persist(AnnouncementFeedEntity.builder().scopeType(scope).scopeId(scopeId).sourceType(type).sourceId(sourceId)
                .authorId(author).titleCache("S7Cの告知-" + tag).excerptCache("S7Cの要約-" + tag).visibility(visibility)
                .build());
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "@s7c-calls.example.com")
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
