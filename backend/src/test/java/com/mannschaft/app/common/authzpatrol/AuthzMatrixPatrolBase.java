package com.mannschaft.app.common.authzpatrol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Kind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeKind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Violation;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/**
 * 認可の機械巡回試験（戦役 CMP-261216-0851「認可の根治 第一陣」）の実コンテキスト版の土台。説明と読み方は
 * {@code docs/security/authz_matrix_patrol.md}。
 *
 * <p>先行リリース範囲内の全 API（分類台帳 {@code docs/security/authz_scope_in_classification.tsv} の 988 行）を、実コンテキストの
 * MockMvc で複数の主体（未認証／所属なし／対象スコープの MEMBER・ADMIN／別テナントの ADMIN）として叩き、
 * 不変条件（{@link PatrolEngine} の Javadoc）を確かめる。<b>目的は現状の欠陥を数え上げることで、緑にすることではない</b>。
 * 違反は例外台帳 {@value PatrolLedger#LEDGER} に載せ、実測と完全一致で緑にする。製品は直さない。</p>
 *
 * <p>既存の巡回 IT（{@code ExtendedScopeInScopePatrolIT}）の仕組みを踏襲する: {@link AbstractMySqlIntegrationTest} の共有コンテキスト
 * （構成キーを増やさない）、{@code user(id).roles(..)} による認証、実コンテキストの {@link RequestMappingHandlerMapping} から
 * Controller のメソッドを引いてパス変数・必須クエリを型に合わせて埋める方式、固定 ID の試験データの後始末。</p>
 *
 * <p>4 shard（{@link PatrolShards}）の各サブクラスが分類台帳の 4 分の 1 ずつを受け持つ。専用タスク {@code authzPatrolTest}
 * だけが走らせる（タグ {@code authz-patrol}。通常の {@code test} には含まれない）。</p>
 */
@Tag("authz-patrol")
abstract class AuthzMatrixPatrolBase extends AbstractMySqlIntegrationTest {

    static final String REGENERATE_ENV = "AUTHZ_PATROL_REGENERATE";
    static final String OUT_DIR = "build/authz-patrol";
    /** 1 回の Gradle 実行（1 JVM）の識別子。4 shard の報告・台帳が同じ実行のものか、集計スクリプトが照合する。 */
    static final String RUN_ID = UUID.randomUUID().toString();

    private static final long NO_SUCH_ID = 999_999_999L;
    private static final String NO_SUCH_SLUG = "azp-no-such-slug";
    private static final String NO_SUCH_TOKEN = "azp-patrol";
    private static final String NO_SUCH_UUID = "00000000-0000-7000-8000-00000000a330";
    private static final long USER_BASE = 926_300_000L;
    private static final Pattern VAR = Pattern.compile("\\{([^}/]+)}");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** shard → 試験データ（後始末のため static）。 */
    private static final Map<Integer, Fixture> FIXTURES = new HashMap<>();
    /** shard → 実行結果（1 クラスの中で 1 度だけ巡回する）。 */
    private static final Map<Integer, Run> RUNS = new HashMap<>();
    /** shard → 巡回が作った行の台帳と後始末（{@link PatrolSandbox}）。FIXTURES と同じ寿命。 */
    private static final Map<Integer, PatrolSandbox> SANDBOXES = new HashMap<>();
    /** shard → 試験データ（実在資源を含む）を作るのにかかったミリ秒（所要の計測。AC-23）。 */
    private static final Map<Integer, Long> FIXTURE_MILLIS = new HashMap<>();
    /** 試験データ（{@link Fixture}）→ 資源隊が作った実在資源（{@link PatrolResources}）。作り直した組（{@code runFresh}）の分も別に持つ。 */
    private static final Map<Fixture, PatrolResources> RESOURCES = new HashMap<>();
    /** この JVM で実際に巡回を走らせた通番（結果の使い回しでないことの証拠。報告に書く）。 */
    private static final AtomicLong RUN_SERIAL = new AtomicLong();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @PersistenceContext
    private EntityManager em;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    /** このクラスが受け持つ shard（0..3）。 */
    abstract int shard();

    // =====================================================================
    // 試験データ
    // =====================================================================

    /**
     * 利用者 6 人とテナント 3 つ。
     * <ul>
     *   <li>テナント A（チーム・組織）: ADMIN は両方の ADMIN、MEMBER は両方の MEMBER、OUTSIDER はどこにも所属しない。</li>
     *   <li>テナント B（別チーム・別組織）: OTHER_ADMIN がその ADMIN（別テナントの管理者）。</li>
     *   <li>テナント C: チームと組織が<b>同じ数値 ID・同じ slug</b>（種別の取り違え用）。C_TEAM_ADMIN はチーム C だけ、C_ORG_ADMIN は組織 C だけの ADMIN。</li>
     * </ul>
     * A・B・C はいずれも非公開（チーム MEMBERS_AND_ABOVE、組織 PRIVATE）にして、公開範囲による素通しを巡回の違反に混ぜない。
     */
    record Fixture(long admin, long member, long outsider, long otherAdmin, long cTeamAdmin, long cOrgAdmin,
                   long teamA, String teamASlug, long orgA, String orgASlug,
                   long teamB, long orgB,
                   long idC, String slugC) {
        long userOf(Subject s) {
            return switch (s) {
                case UNAUTH -> -1;
                case OUTSIDER -> outsider;
                case MEMBER -> member;
                case ADMIN -> admin;
                case CROSS_TENANT_ADMIN -> otherAdmin;
                case CONFUSION_TEAM_ADMIN -> cTeamAdmin;
                case CONFUSION_ORG_ADMIN -> cOrgAdmin;
                default -> PatrolPrincipals.of(teamA).userOf(s);
            };
        }
    }

    /** この shard の試験データ（無ければ作る）。作る途中で落ちても、作りかけの行は {@link PatrolSandbox#guarded} が後始末する。 */
    private Fixture ensureFixture() {
        synchronized (FIXTURES) {
            Fixture f = FIXTURES.get(shard());
            if (f == null) {
                PatrolSandbox sb = new PatrolSandbox(jdbc);
                long t0 = System.nanoTime();
                f = buildFixture(sb);
                FIXTURE_MILLIS.put(shard(), (System.nanoTime() - t0) / 1_000_000L);
                SANDBOXES.put(shard(), sb);
                FIXTURES.put(shard(), f);
            }
            return f;
        }
    }

    private PatrolSandbox ensureSandbox() {
        ensureFixture();
        return SANDBOXES.get(shard());
    }

    /** 新しい ID・slug（{@link PatrolIds}）で試験データを作り、作った識別子を {@code sb} に記録する。 */
    private Fixture buildFixture(PatrolSandbox sb) {
        try {
            return sb.guarded(() -> new TransactionTemplate(transactionManager).execute(tx -> createFixture(shard(), sb)));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("巡回の試験データを作れなかった", e);
        }
    }

    /** 作り直し・失敗時に、この shard の試験データと結果の保持を捨てる（次の呼び出しは新しい ID で作り直す）。 */
    private void discardShard() {
        synchronized (FIXTURES) {
            PatrolSandbox sb = SANDBOXES.remove(shard());
            FIXTURES.remove(shard());
            RUNS.remove(shard());
            if (sb != null) {
                sb.cleanup();
            }
        }
    }

    /**
     * 後続の隊の編集点（資源隊）: 実在資源をここで作り、{@code sb} に記録・登録する（{@link PatrolSandbox} の Javadoc）。
     * 作ったテーブル・行を記録しない資源は、後始末も状態比較（AC-5）も対象にならない。トランザクション内で呼ばれる。
     */
    void createResources(Fixture f, PatrolSandbox sb) {
        PatrolResources made = PatrolResources.create(em, transactionManager, f, sb);
        synchronized (RESOURCES) {
            RESOURCES.put(f, made);
        }
        registerControlSideEffects(sb);
    }

    /**
     * 正常対照（委譲 DEPUTY・ADMIN の書き込み。AC-16）が成功すると作られる・変わる行の表を、巡回の持ち物として登録する（統合隊）。
     * 要求ごとに {@link PatrolStateGuard} が要求前へ戻し、組の終わりの行数比較（{@code WRITE_ROWS_CHANGED}）に正当な成功の副作用が混ざらない。
     * 拒否が期待される主体の書き込みでこれらの行が変われば {@code WRITE_STATE_CHANGED} として検出される。
     * 登録は表ごとに置き換えなので、資源隊が UUID 条件で登録した表も、ここではスコープ条件（資源隊の行を含む）で登録し直す。
     */
    private static void registerControlSideEffects(PatrolSandbox sb) {
        String scope = "(scope_type = 'TEAM' AND scope_id IN ({teams})) OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs}))";
        sb.registerOwned("notifications", "user_id IN ({users})");
        // 監査ログは資源の状態ではなく記録（拒否された要求の可視性検査も監査を残す。例: 予定の活動同期プレビューを
        // 別テナント管理者が叩くと 2 行）。要求ごとの状態比較の対象にすると正当な拒否の記録を違反に数えるので、後始末
        // （作成時点の最大 ID より後を消す）にし、組の終わりの行数比較は巡回由来の行の増加だけを数えない形に絞る（PatrolAuditLogCheck）
        sb.registerEphemeral("audit_logs", "id", null);
        sb.registerOwned("bulletin_categories", scope);
        sb.registerOwned("bulletin_archive_folders", scope);
        sb.registerOwned("blog_posts", "team_id IN ({teams}) OR organization_id IN ({orgs}) OR author_id IN ({users})");
        sb.registerOwned("survey_questions", "survey_id IN (SELECT id FROM surveys WHERE " + scope + ")");
        sb.registerOwned("confirmable_notification_templates", scope);
        sb.registerOwned("confirmable_recipient_groups", scope);
        // 親の表を引く副問い合わせにすると、後始末で親を先に消したとき子が残る。宛先（自スコープ）の列で選ぶ
        sb.registerOwned("confirmable_recipient_group_targets",
                "(target_type = 'TEAM' AND target_id IN ({teams})) OR (target_type = 'ORGANIZATION' AND target_id IN ({orgs}))");
        sb.registerOwned("confirmable_notifications", scope);
        sb.registerOwned("announcement_feeds", "author_id IN ({users})");
        // 投稿の編集履歴（正常対照の PATCH が作る）。自前の持ち主の列が無いので、巡回の投稿の子で選ぶ。後始末は投稿を先に
        // 消す（登録順）ので、そのときは親を失った行（外部キーがあるので通常は存在しない）として選ぶ
        sb.registerOwned("timeline_post_edits", "timeline_post_id IN (SELECT id FROM timeline_posts WHERE user_id IN ({users})"
                + " OR (scope_type = 'TEAM' AND scope_id IN ({teams})) OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs})))"
                + " OR timeline_post_id NOT IN (SELECT id FROM timeline_posts)");
        // ブログ記事の改訂履歴（正常対照の PUT が作る）。編集者は巡回の利用者
        sb.registerOwned("blog_post_revisions", "editor_id IN ({users})");
        // 確認通知の宛先（正常対照の送信が作る）。親を消した後は、親を失った行として選ぶ（上の編集履歴と同じ）
        sb.registerOwned("confirmable_notification_targets", "confirmable_notification_id IN (SELECT id FROM confirmable_notifications"
                + " WHERE (scope_type = 'TEAM' AND scope_id IN ({teams})) OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs})))"
                + " OR confirmable_notification_id NOT IN (SELECT id FROM confirmable_notifications)");
        // 通知の一斉配信ジョブ（確認通知の送信が積む）。実行者は巡回の利用者
        sb.registerOwned("notification_fanout_jobs", "actor_id IN ({users})"
                + " OR (scope_type = 'TEAM' AND scope_ref IN ({teams})) OR (scope_type = 'ORGANIZATION' AND scope_ref IN ({orgs}))");
        sb.registerOwned("dashboard_widget_role_visibility", scope);
    }

    /** この試験データの実在資源（作っていなければ null）。 */
    private static PatrolResources resourcesOf(Fixture f) {
        synchronized (RESOURCES) {
            return RESOURCES.get(f);
        }
    }

    /**
     * 主体隊の編集点: 権限の seed（{@link PatrolPermissionSeed}）と追加主体（{@link PatrolPrincipals}）を作る。資源の作成
     * （{@link #createResources}）より前に呼ばれる（資源の作成者を追加主体にできるように）。トランザクション内で呼ばれる。
     */
    void createPrincipals(Fixture f, PatrolSandbox sb) {
        PatrolPermissionSeed.Counts counts = PatrolPermissionSeed.ensure(jdbc, cacheManager);
        synchronized (SEED_COUNTS) {
            SEED_COUNTS.putIfAbsent("first", counts);
            SEED_COUNTS.put("last", counts);
        }
        PatrolPrincipals.create(em, f.teamA(), f.orgA(), f.admin(), sb, USER_BASE, PatrolDelegations.standard().allPermissions());
    }

    /** 権限の seed の前後の件数（最初の組と直近の組。報告用）。 */
    private static final Map<String, PatrolPermissionSeed.Counts> SEED_COUNTS = new HashMap<>();

    /** 実在資源の参照口（{@link PatrolResourceIds}）。この shard の試験データの資源隊の実在資源（作れていなければ null）。 */
    PatrolResourceIds resources() {
        return resourcesOf(ensureFixture());
    }

    /**
     * 正常に成功し得る書き込みの許可リスト（{@link PatrolWritePolicy}）。主体隊（{@link PatrolPrincipalContracts}）と資源隊
     * （{@link PatrolResourceControls}。実在資源の ID を本文に入れるので、巡回する試験データの資源を渡す）を順に呼ぶ 2 段の形。
     */
    PatrolWritePolicy writePolicy(Fixture f) {
        PatrolWritePolicy.Builder b = PatrolWritePolicy.builder();
        PatrolResources res = resourcesOf(f);
        PatrolPrincipalContracts.register(b, PatrolDelegations.standard(), PatrolResourceControls.bodies(res));
        PatrolResourceControls.register(b, res);
        return b.build();
    }

    private Fixture createFixture(int shard, PatrolSandbox sb) {
        long maxUser = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM users").getSingleResult()).longValue();
        long u = PatrolIds.JVM.allocate("users", maxUser, USER_BASE, 10);
        long maxId = ((Number) em.createNativeQuery(
                "SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), (SELECT COALESCE(MAX(id), 0) FROM organizations))")
                .getSingleResult()).longValue();
        long b = PatrolIds.JVM.allocate("tenants", maxId, 0, 10) - 1;
        PatrolIds ids = PatrolIds.JVM;
        Fixture f = new Fixture(u, u + 1, u + 2, u + 3, u + 4, u + 5,
                b + 1, ids.slug("azp" + shard + "-ta"), b + 2, ids.slug("azp" + shard + "-oa"),
                b + 3, b + 4, b + 5, ids.slug("azp" + shard + "-c"));
        // 作る前に記録する（途中で落ちても、記録した識別子の行だけが後始末の対象になる）
        for (long user : new long[]{f.admin(), f.member(), f.outsider(), f.otherAdmin(), f.cTeamAdmin(), f.cOrgAdmin()}) {
            sb.recordUser(user);
        }
        for (long team : new long[]{f.teamA(), f.teamB(), f.idC()}) {
            sb.recordTeam(team);
        }
        for (long org : new long[]{f.orgA(), f.orgB(), f.idC()}) {
            sb.recordOrg(org);
        }
        insertTeam(f.teamA(), "巡回 チームA", f.teamASlug());
        insertOrg(f.orgA(), "巡回 組織A", f.orgASlug());
        insertTeam(f.teamB(), "巡回 チームB", ids.slug("azp" + shard + "-tb"));
        insertOrg(f.orgB(), "巡回 組織B", ids.slug("azp" + shard + "-ob"));
        insertTeam(f.idC(), "巡回 チームC", f.slugC());
        insertOrg(f.idC(), "巡回 組織C", f.slugC());
        for (long user : new long[]{f.admin(), f.member(), f.outsider(), f.otherAdmin(), f.cTeamAdmin(), f.cOrgAdmin()}) {
            MembershipTestHelper.insertActiveUser(em, user);
        }
        // 所属（memberships）＋権限ロール（user_roles）の両方を持つ ADMIN（本番と同じ形）
        member(f.admin(), f.teamA(), f.orgA(), true);
        member(f.member(), f.teamA(), f.orgA(), false);
        member(f.otherAdmin(), f.teamB(), f.orgB(), true);
        member(f.cTeamAdmin(), f.idC(), null, true);
        member(f.cOrgAdmin(), null, f.idC(), true);
        createPrincipals(f, sb);
        createResources(f, sb);
        return f;
    }

    private void member(long user, Long team, Long org, boolean admin) {
        if (team != null) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team, RoleKind.MEMBER);
            if (admin) {
                MembershipTestHelper.insertUserRole(em, user, "ADMIN", team, null);
            }
        }
        if (org != null) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            if (admin) {
                MembershipTestHelper.insertUserRole(em, user, "ADMIN", null, org);
            }
        }
    }

    private void insertTeam(long id, String name, String slug) {
        PatrolFixtures.insertTeam(em, id, name, slug);
    }

    private void insertOrg(long id, String name, String slug) {
        PatrolFixtures.insertOrg(em, id, name, slug);
    }

    /** クラスの終わりに、組が作った行をすべて後始末する（準備途中・巡回途中で落ちた組も、記録した識別子の行を消す）。 */
    @AfterAll
    static void cleanupFixtures() {
        List<PatrolSandbox> all;
        synchronized (FIXTURES) {
            all = new ArrayList<>(SANDBOXES.values());
            SANDBOXES.clear();
            FIXTURES.clear();
            RUNS.clear();
        }
        RuntimeException failure = null;
        long cleanupStart = System.nanoTime();
        for (PatrolSandbox sb : all) {
            try {
                sb.cleanup();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        System.out.printf("[authz-patrol] 後始末（%d 組）: %d ms%n", all.size(), (System.nanoTime() - cleanupStart) / 1_000_000L);
        if (failure != null) {
            throw failure;
        }
    }

    // =====================================================================
    // 巡回の実行
    // =====================================================================

    /**
     * @param clientCalls MockMvc へ実際に発行した要求の数（判定エンジンの集計 {@code calls} とは別に数える。結果の使い回しでない証拠）
     * @param serial      この JVM で巡回を実際に走らせた通番
     * @param teamA       この実行が使ったチーム A の ID（作り直しで別 ID になる証拠）
     */
    record Run(Result result, Map<String, Integer> rowCountChanges, int rowsInShard, long millis, int clientCalls, long serial,
               long teamA, Map<String, long[]> timings, long jvmUptimeAtStart) {
    }

    private synchronized Run run() throws IOException {
        Run cached = RUNS.get(shard());
        if (cached != null) {
            return cached;
        }
        Fixture fixture = ensureFixture();
        PatrolSandbox sb = SANDBOXES.get(shard());
        Run run;
        try {
            run = runOn(fixture, sb);
        } catch (Exception | Error e) {
            // 失敗した組の試験データは残さない（後続の試験は新しい ID で作り直す）
            try {
                discardShard();
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            if (e instanceof IOException io) {
                throw io;
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            if (e instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException(e);
        }
        RUNS.put(shard(), run);
        report(run);
        return run;
    }

    /**
     * 同じ JVM で、この shard の試験データを新しい ID で作り直して巡回をもう一度走らせる（結果は保持せず、終わったら後始末する。
     * AC-1: 同じ JVM 内の再利用でも違反集合・要求数が同じ。AC-3: 作り直しの ID が先の実行と重ならない）。
     */
    private Run runFresh() throws Exception {
        PatrolSandbox sb = new PatrolSandbox(jdbc);
        long t0 = System.nanoTime();
        Fixture fixture = buildFixture(sb);
        long built = System.nanoTime();
        try {
            return sb.guarded(() -> runOn(fixture, sb));
        } finally {
            long c0 = System.nanoTime();
            sb.cleanup();
            System.out.printf("[authz-patrol shard%d] 作り直し: 準備 %d ms / 後始末 %d ms%n", shard(), (built - t0) / 1_000_000L,
                    (System.nanoTime() - c0) / 1_000_000L);
        }
    }

    private Run runOn(Fixture fixture, PatrolSandbox sb) throws Exception {
        long start = System.currentTimeMillis();
        long jvmUptime = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime();
        PatrolTimings timings = PatrolTimings.start();
        long serial = RUN_SERIAL.incrementAndGet();
        List<PatrolRow> rows = PatrolShards.rowsOf(PatrolRow.loadClassification(), shard());
        RealUrls urls = new RealUrls(fixture);
        enableFeatureKeys(rows, urls);
        MockMvcClient client = new MockMvcClient(fixture);
        PatrolEngine engine = new PatrolEngine(urls, client, settling(sb.guard()), writePolicy(fixture));
        timings.time("run.readPhase", () -> {
            engine.runReadPhase(rows);
            return null;
        });
        // 書き込み系は拒否が期待される主体でしか叩かない（AC-13）。巡回の前後で全テーブルの行数が変わらないことを確かめる。
        // 要求ごとの状態比較・復元（WRITE_STATE_CHANGED）は PatrolStateGuard が行う
        Map<String, Long> before = timings.time("run.rowCounts", () -> PatrolSandbox.rowCounts(jdbc));
        PatrolAuditLogCheck audit = PatrolAuditLogCheck.start(jdbc);
        timings.time("run.writePhase", () -> {
            engine.runWritePhase(rows);
            return null;
        });
        Map<String, Long> after = timings.time("run.rowCounts", () -> PatrolSandbox.rowCounts(jdbc));
        Map<String, Integer> changes = new TreeMap<>();
        for (Map.Entry<String, Long> e : after.entrySet()) {
            long b = before.getOrDefault(e.getKey(), 0L);
            if (b != e.getValue()) {
                changes.put(e.getKey(), (int) (e.getValue() - b));
            }
        }
        Set<String> ignored = ignoredRowCountTables();
        // 監査ログは巡回由来の行の増加だけを数えない（PatrolAuditLogCheck）。それ以外の変化は WRITE_ROWS_CHANGED
        for (String problem : audit.problems(jdbc, sb.scope())) {
            engine.result().addViolation(new Violation(PatrolLedger.ROWCOUNT, "shard" + shard() + "/" + PatrolAuditLogCheck.TABLE, null,
                    "WRITE_ROWS_CHANGED", problem));
        }
        for (Map.Entry<String, Integer> e : changes.entrySet()) {
            if (!ignored.contains(e.getKey()) && !e.getKey().equals(PatrolAuditLogCheck.TABLE)) {
                engine.result().addViolation(new Violation(PatrolLedger.ROWCOUNT, "shard" + shard() + "/" + e.getKey(), null,
                        "WRITE_ROWS_CHANGED", "書き込み系の巡回で行数が " + e.getValue() + " 変化"));
            }
        }
        return new Run(engine.result(), changes, rows.size(), System.currentTimeMillis() - start, client.calls.get(), serial,
                fixture.teamA(), timings.snapshotMillis(), jvmUptime);
    }

    /**
     * 書き込み要求の前後で、非同期の後処理（{@code @Async} のイベントリスナー。通知の作成など）が終わるのを待ってから状態を取る
     * （統合隊）。正常対照の書き込みが成功すると、通知などが別スレッドで後から作られ、要求ごとの状態比較・復元
     * （{@link PatrolStateGuard}）の復元の後に行が増えて「復元できない」になっていた。待つのはアプリのスレッドプール
     * （{@link ThreadPoolTaskExecutor}）が空になるまで（上限 {@value #SETTLE_LIMIT_MILLIS} ミリ秒）。
     */
    private PatrolEngine.WriteGuard settling(PatrolEngine.WriteGuard inner) {
        List<ThreadPoolTaskExecutor> pools = new ArrayList<>(applicationContext.getBeansOfType(ThreadPoolTaskExecutor.class).values());
        java.util.function.BooleanSupplier busy = () -> pools.stream().anyMatch(p -> p.getActiveCount() > 0
                || (p.getThreadPoolExecutor() != null && !p.getThreadPoolExecutor().getQueue().isEmpty()));
        Runnable settle = () -> {
            if (!busy.getAsBoolean()) {
                return; // ほとんどの要求は後処理を積まない。待たずに進む
            }
            long deadline = System.currentTimeMillis() + SETTLE_LIMIT_MILLIS;
            int idle = 0;
            // 後処理が別の後処理を積むことがあるので、続けて 2 回空を見るまで待つ
            while (idle < 2 && System.currentTimeMillis() < deadline) {
                idle = busy.getAsBoolean() ? 0 : idle + 1;
                if (idle < 2) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        };
        return new PatrolEngine.WriteGuard() {
            private long requestStart;

            @Override
            public Object begin() {
                PatrolTimings t = PatrolTimings.current();
                t.time("write.settle", () -> {
                    settle.run();
                    return null;
                });
                Object token = t.time("write.begin", inner::begin);
                requestStart = System.nanoTime();
                return token;
            }

            @Override
            public String end(Object token) {
                PatrolTimings t = PatrolTimings.current();
                t.add("write.request", System.nanoTime() - requestStart);
                t.time("write.settle", () -> {
                    settle.run();
                    return null;
                });
                return t.time("write.end", () -> inner.end(token));
            }

            @Override
            public void abort(Object token, Throwable cause) {
                PatrolTimings t = PatrolTimings.current();
                t.add("write.request", System.nanoTime() - requestStart);
                settle.run();
                t.time("write.abort", () -> {
                    inner.abort(token, cause);
                    return null;
                });
            }
        };
    }

    private static final long SETTLE_LIMIT_MILLIS = 5_000;

    /** 巡回が自分で作る観測用の行（リクエストの記録など）。テーブル名の一覧は資源 {@code authz_patrol/rowcount_ignored_tables.txt}（理由つき）。 */
    private static Set<String> ignoredRowCountTables() throws IOException {
        Path p = Files.exists(Paths.get("src/test/resources/authz_patrol/rowcount_ignored_tables.txt"))
                ? Paths.get("src/test/resources/authz_patrol/rowcount_ignored_tables.txt")
                : Paths.get("backend/src/test/resources/authz_patrol/rowcount_ignored_tables.txt");
        Set<String> names = new TreeSet<>();
        if (!Files.exists(p)) {
            return names;
        }
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if (c.length != 2 || c[1].isBlank()) {
                throw new IllegalStateException("行数の無視リストは「テーブル名<TAB>理由」: " + line);
            }
            names.add(c[0]);
        }
        return names;
    }

    /** 本番と同じく機能別キーは有効にする（試験スキーマは seed を流さず、行の無いキーはフェイルクローズで閉じる）。 */
    private void enableFeatureKeys(List<PatrolRow> rows, RealUrls urls) {
        Set<String> keys = new TreeSet<>();
        for (PatrolRow row : rows) {
            HandlerMethod h = urls.handler(row);
            if (h == null) {
                continue;
            }
            collect(keys, h.getMethod().getAnnotation(RequireFeature.class));
            collect(keys, h.getBeanType().getAnnotation(RequireFeature.class));
        }
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, keys.toArray(String[]::new));
    }

    private static void collect(Set<String> keys, RequireFeature rf) {
        if (rf != null) {
            keys.addAll(Arrays.asList(rf.value()));
        }
    }

    // =====================================================================
    // 要求の出し手
    // =====================================================================

    private final class MockMvcClient implements Client {
        private final Fixture fixture;
        /** MockMvc へ実際に発行した要求の数。 */
        final AtomicInteger calls = new AtomicInteger();

        MockMvcClient(Fixture fixture) {
            this.fixture = fixture;
        }

        @Override
        public Obs call(Subject subject, String method, String url, boolean multipart) {
            return call(subject, method, url, multipart, null);
        }

        @Override
        public Obs call(Subject subject, String method, String url, boolean multipart, String requestBody) {
            calls.incrementAndGet();
            HttpMethod http = HttpMethod.valueOf(method);
            MockHttpServletRequestBuilder rb;
            if (multipart) {
                rb = MockMvcRequestBuilders.multipart(http, url);
            } else {
                rb = MockMvcRequestBuilders.request(http, url);
                if (http != HttpMethod.GET && http != HttpMethod.DELETE) {
                    String expanded = PatrolPrincipalContracts.expandBody(requestBody,
                            Map.of("teamA", fixture.teamA(), "orgA", fixture.orgA(), "member", fixture.member()));
                    rb.contentType(MediaType.APPLICATION_JSON).content(expanded == null ? "{}" : expanded);
                }
            }
            if (subject != Subject.UNAUTH) {
                rb.with(user(Long.toString(fixture.userOf(subject))).roles("USER"));
            }
            try {
                MvcResult r = mockMvc.perform(rb).andReturn();
                String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
                String code = null;
                String message = null;
                try {
                    JsonNode tree = JSON.readTree(body);
                    JsonNode err = tree.path("error");
                    code = textOrNull(err.isMissingNode() ? tree.path("code") : err.path("code"));
                    message = textOrNull(err.isMissingNode() ? tree.path("message") : err.path("message"));
                } catch (Exception ignored) {
                    // JSON でない本文（空・HTML 等）は code・message なし
                }
                return new Obs(r.getResponse().getStatus(), code, message, handlerKey(r.getHandler()), false, null);
            } catch (Exception e) {
                Throwable cause = e;
                while (cause.getCause() != null && cause.getCause() != cause) {
                    cause = cause.getCause();
                }
                if (cause instanceof AccessDeniedException) {
                    return new Obs(403, null, null, null, false, "未処理の AccessDeniedException");
                }
                if (cause instanceof AuthenticationException) {
                    return new Obs(401, null, null, null, false, "未処理の AuthenticationException");
                }
                return new Obs(500, null, null, null, true, cause.getClass().getSimpleName());
            }
        }
    }

    private static String textOrNull(JsonNode n) {
        return n == null || n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static String handlerKey(Object handler) {
        if (handler instanceof HandlerMethod hm) {
            return hm.getBeanType().getName() + "#" + hm.getMethod().getName();
        }
        return null;
    }

    // =====================================================================
    // URL の作り手（パス変数・クエリを Controller の引数の名前と型から埋める）
    // =====================================================================

    private final class RealUrls implements UrlFactory {
        private final Fixture f;
        /** 資源隊が作った実在資源（無ければ従来どおり存在しない値で埋める）。 */
        private final PatrolResources resources;
        /** 直近の {@link #url} の対象行（資源の値を行のパスから引く）。 */
        private PatrolRow currentRow;
        /** 同じ method・パスに JSON 用と multipart 用の 2 つのハンドラがあるときは、登録の順序に依存せず JSON 用を選ぶ。 */
        private record Entry(HandlerMethod handler, boolean multipart) {
        }

        private final Map<String, Entry> index = new HashMap<>();

        RealUrls(Fixture f) {
            this.f = f;
            this.resources = resourcesOf(f);
            for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
                Set<RequestMethod> methods = e.getKey().getMethodsCondition().getMethods();
                boolean multipart = e.getKey().getConsumesCondition().getConsumableMediaTypes().stream()
                        .anyMatch(m -> m.isCompatibleWith(MediaType.MULTIPART_FORM_DATA));
                for (String pattern : e.getKey().getPatternValues()) {
                    for (RequestMethod m : methods) {
                        String key = m.name() + " " + pattern;
                        Entry old = index.get(key);
                        if (old == null || (old.multipart() && !multipart)) {
                            index.put(key, new Entry(e.getValue(), multipart));
                        }
                    }
                }
            }
        }

        HandlerMethod handler(PatrolRow row) {
            Entry entry = index.get(row.method() + " " + row.path());
            return entry == null ? null : entry.handler();
        }

        @Override
        public boolean multipart(PatrolRow row) {
            Entry entry = index.get(row.method() + " " + row.path());
            return entry != null && entry.multipart();
        }

        @Override
        public ScopeShape shape(PatrolRow row) {
            boolean team = false;
            boolean org = false;
            boolean generic = false;
            String prev = "";
            for (String seg : row.path().split("/", -1)) {
                Matcher m = VAR.matcher(seg);
                if (m.matches()) {
                    String name = m.group(1).split(":", 2)[0];
                    if (PatrolEngine.isGenericScopeVar(name)) {
                        generic = true;
                    } else if (PatrolEngine.isTeamVar(prev, name)) {
                        team = true;
                    } else if (PatrolEngine.isOrgVar(prev, name)) {
                        org = true;
                    }
                }
                prev = seg;
            }
            HandlerMethod h = handler(row);
            if (h != null) {
                for (MethodParameter mp : h.getMethodParameters()) {
                    mp.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
                    RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
                    if (rp == null) {
                        continue;
                    }
                    String name = !rp.name().isEmpty() ? rp.name() : mp.getParameterName();
                    if (name == null) {
                        continue;
                    }
                    if (PatrolEngine.isGenericScopeVar(name)) {
                        generic = true;
                    } else if (PatrolEngine.isTeamVar("", name)) {
                        team = true;
                    } else if (PatrolEngine.isOrgVar("", name)) {
                        org = true;
                    }
                }
            }
            // パスにチーム・組織の変数があれば、それが対象の種別を決める（クエリの scopeType 等は同じ種別で埋める）
            return new ScopeShape(team, org, generic && !team && !org);
        }

        /** 別テナント B の slug（作成時にしか持たないので DB から引いて覚える。子資源の越境 AC-13 の親スコープ用）。 */
        private final Map<String, String> slugs = new HashMap<>();

        private String slugOf(String table, long id) {
            return slugs.computeIfAbsent(table + ":" + id,
                    k -> jdbc.queryForObject("SELECT slug FROM " + table + " WHERE id = ?", String.class, id));
        }

        /** 直近の {@link #url} で、実在の ID・slug を入れられないスコープ変数（UUID 型など）があったか。 */
        private boolean unrealScope;

        /** {@link #childUrl} の間だけ: 子資源の変数名と、その値を取るテナント（資源隊の {@link PatrolResourceIds} から引く）。 */
        private String childVar;
        private Tenant childTenant;
        private boolean childUnresolved;
        private boolean childSubstituted;
        /**
         * {@link #childUrl} の間だけ true: PUBLIC 区分の行でも公開テナント D を使わず、テナント A の非公開の親スコープ・資源で URL を作る
         * （子資源の存在秘匿は「非公開の実在資源」と「不在」を比べる。公開資源の 200 は正しい応答で、比べる意味がない）。
         */
        private boolean privateOnly;
        private PatrolRow childRow;

        /** 子資源の検査（AC-12・AC-13）の URL。資源隊の実在資源が無ければ null（「資源未対応」）。 */
        @Override
        public String childUrl(PatrolRow row, UrlSpec scope, Tenant child, String var) {
            if (resources == null) {
                return null;
            }
            // 要否表の資源変数は「threadId,replyId」のように親から順に並ぶことがある。差し替えるのは末端の子（最後の変数）で、
            // 途中の親（スレッド等）は親スコープと同じテナントの実在資源で埋める（url の通常の解決）。
            // 変数名をそのまま比べると複数変数の行で一度も差し替わらず、実在と不在が同じ URL になって検査が空回りした（統合隊）
            childVar = var.contains(",") ? var.substring(var.lastIndexOf(',') + 1).trim() : var.trim();
            childTenant = child;
            childRow = row;
            childUnresolved = false;
            childSubstituted = false;
            privateOnly = true;
            try {
                String u = url(row, scope);
                // 子の変数がパス・クエリに現れなかった行は、差し替えられないので作らない（「資源未対応」に数える）
                return childUnresolved || !childSubstituted ? null : u;
            } finally {
                childVar = null;
                childTenant = null;
                privateOnly = false;
            }
        }

        /** {@link #authorUrl} の間だけ: 作成者本人（権限なし DEPUTY）名義の資源で埋める変数名（行の末端の資源変数）。 */
        private String authorVar;
        private boolean authorUnresolved;
        private boolean authorSubstituted;

        /**
         * 作成者本人の経路（AC-16 ②）の URL。行の末端の資源変数を、権限なし DEPUTY が作成した実在資源で埋める（途中の親資源・スコープは
         * テナント A の非公開の実在資源）。埋められなければ null（理由は {@link #authorSkipReason}）。
         */
        @Override
        public String authorUrl(PatrolRow row) {
            List<String> vars = PatrolChildContracts.resourceVars(row.path());
            if (resources == null || vars.isEmpty()) {
                return null;
            }
            authorVar = vars.get(vars.size() - 1);
            authorUnresolved = false;
            authorSubstituted = false;
            privateOnly = true;
            try {
                String u = url(row, UrlSpec.real());
                return authorUnresolved || !authorSubstituted ? null : u;
            } finally {
                authorVar = null;
                privateOnly = false;
            }
        }

        @Override
        public String authorSkipReason(PatrolRow row) {
            List<String> vars = PatrolChildContracts.resourceVars(row.path());
            if (resources == null) {
                return "資源隊の実在資源が無い";
            }
            if (vars.isEmpty()) {
                return "パスに資源変数が無く、作成者本人の資源を指せない";
            }
            return resources.authorMissingReason(row, vars.get(vars.size() - 1));
        }

        /** 個別契約の URL（T12 は組織 A の通常投稿）。 */
        @Override
        public String contractUrl(PatrolRow row, PatrolWritePolicy.Contract c, String real) {
            return PatrolPrincipalContracts.contractUrl(row, real, PatrolPrincipals.of(f.teamA()));
        }

        @Override
        public String url(PatrolRow row, UrlSpec spec) {
            HandlerMethod handler = handler(row);
            if (handler == null) {
                return null;
            }
            unrealScope = false;
            currentRow = row;
            Map<String, MethodParameter> pathParams = new HashMap<>();
            List<MethodParameter> queries = new ArrayList<>();
            for (MethodParameter mp : handler.getMethodParameters()) {
                mp.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
                PathVariable pv = mp.getParameterAnnotation(PathVariable.class);
                if (pv != null) {
                    pathParams.put(!pv.name().isEmpty() ? pv.name() : mp.getParameterName(), mp);
                }
                RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
                if (rp != null && mp.getParameterType() != Optional.class && !Map.class.isAssignableFrom(mp.getParameterType())) {
                    String name = !rp.name().isEmpty() ? rp.name() : mp.getParameterName();
                    boolean required = rp.required() && ValueConstants.DEFAULT_NONE.equals(rp.defaultValue());
                    boolean scopeish = name != null && (PatrolEngine.isGenericScopeVar(name)
                            || PatrolEngine.isTeamVar("", name) || PatrolEngine.isOrgVar("", name));
                    if (required || scopeish) {
                        queries.add(mp);
                    }
                }
            }
            String[] segs = row.path().split("/", -1);
            StringBuilder out = new StringBuilder();
            String prev = "";
            for (int i = 0; i < segs.length; i++) {
                if (i > 0) {
                    out.append('/');
                }
                Matcher m = VAR.matcher(segs[i]);
                if (m.matches()) {
                    String name = m.group(1).split(":", 2)[0];
                    out.append(value(name, prev, pathParams.get(name), spec, false));
                } else {
                    out.append(segs[i]);
                }
                prev = segs[i];
            }
            StringBuilder query = new StringBuilder();
            for (MethodParameter mp : queries) {
                RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
                String name = !rp.name().isEmpty() ? rp.name() : mp.getParameterName();
                String v = value(name, "", mp, spec, true);
                query.append(query.length() == 0 ? '?' : '&').append(name).append('=')
                        .append(UriUtils.encodeQueryParam(v, StandardCharsets.UTF_8));
            }
            // 種別の取り違え（テナント C）と存在秘匿の比較（存在しない側）は、実在する ID・slug を入れられない行では
            // 意味を持たない（実在側と同じ値になる）ので作らない
            if (unrealScope && spec.tenant() != Tenant.A) {
                return null;
            }
            return out + query.toString();
        }

        private String value(String name, String prev, MethodParameter param, UrlSpec spec, boolean query) {
            if (authorVar != null && authorVar.equals(name)) {
                authorSubstituted = true;
                Optional<String> v = resources.authorValueFor(currentRow, name, prev, spec);
                if (v.isEmpty()) {
                    authorUnresolved = true;
                    return NO_SUCH_TOKEN;
                }
                return v.get();
            }
            if (childVar != null && childVar.equals(name)) {
                childSubstituted = true;
                Optional<String> v = resources.privateValueFor(childRow, name, prev, new UrlSpec(childTenant, spec.generic()));
                if (v.isEmpty()) {
                    childUnresolved = true;
                    return NO_SUCH_TOKEN;
                }
                return v.get();
            }
            String lower = name.toLowerCase(Locale.ROOT).replace("_", "");
            Class<?> type = param == null ? String.class : ResolvableType.forMethodParameter(param).resolve(Object.class);
            if (type.isArray() || Collection.class.isAssignableFrom(type)) {
                type = param == null ? String.class : ResolvableType.forMethodParameter(param).getNested(2).resolve(String.class);
            }
            // 実在資源（資源隊）: スコープ変数・userId 以外の資源変数は、作った実在の値で埋める（作っていない種別は従来どおり）
            if (resources != null && currentRow != null && !PatrolEngine.isGenericScopeVar(name)
                    && !PatrolEngine.isTeamVar(prev, name) && !PatrolEngine.isOrgVar(prev, name) && !lower.equals("userid")) {
                Optional<String> real = privateOnly ? resources.privateValueFor(currentRow, name, prev, spec)
                        : resources.valueFor(currentRow, name, prev, spec);
                if (real.isPresent() && fitsType(type, real.get())) {
                    return real.get();
                }
            }
            String v;
            if (PatrolEngine.isGenericScopeVar(name)) {
                v = lower.equals("scopeid") ? scopeId(spec.generic(), spec, slugScopeId(param))
                        : genericToken(spec.generic(), type, query);
            } else if (PatrolEngine.isTeamVar(prev, name)) {
                v = scopeId(ScopeKind.TEAM, spec, lower.contains("slug") || lower.contains("public"));
            } else if (PatrolEngine.isOrgVar(prev, name)) {
                v = scopeId(ScopeKind.ORG, spec, lower.contains("slug") || lower.contains("public"));
            } else if (lower.equals("userid")) {
                v = String.valueOf(f.admin());
            } else if (type == java.time.LocalDate.class) {
                v = LocalDate.now().toString();
            } else if (type == java.time.LocalDateTime.class) {
                v = LocalDate.now().atStartOfDay().toString();
            } else if (type == java.time.OffsetDateTime.class || type == java.time.ZonedDateTime.class
                    || type == java.time.Instant.class) {
                v = LocalDate.now().atStartOfDay() + "Z";
            } else if (type == java.time.YearMonth.class) {
                v = java.time.YearMonth.now().toString();
            } else if (type == java.time.LocalTime.class) {
                v = "09:00";
            } else if (type == Boolean.class || type == boolean.class) {
                v = "false";
            } else if (lower.equals("year")) {
                v = String.valueOf(LocalDate.now().getYear());
            } else if (lower.equals("month")) {
                v = String.valueOf(LocalDate.now().getMonthValue());
            } else if (lower.endsWith("id") || lower.endsWith("ids")) {
                v = String.valueOf(NO_SUCH_ID);
            } else if (isIntegral(type)) {
                v = "1";
            } else {
                v = NO_SUCH_TOKEN;
            }
            // 型に合わない値は引数束縛で 400 になり認可に届かないため、型に合わせて差し替える
            boolean scopeVar = PatrolEngine.isTeamVar(prev, name) || PatrolEngine.isOrgVar(prev, name);
            if (scopeVar && !isRealizableScopeType(type)) {
                unrealScope = true;
            }
            if (type == UUID.class) {
                return NO_SUCH_UUID;
            }
            if (type.isEnum() && !PatrolEngine.isGenericScopeVar(name)) {
                return ((Enum<?>) type.getEnumConstants()[0]).name();
            }
            if (isIntegral(type) && !v.matches("\\d+")) {
                return String.valueOf(NO_SUCH_ID);
            }
            return v;
        }

        /** 直近の対象行が PUBLIC 区分で、公開テナント D を作れている（公開ページの行は D のスコープで叩く）。 */
        private boolean publicRow() {
            return !privateOnly && resources != null && resources.hasPublicTenant() && currentRow != null
                    && "PUBLIC".equals(currentRow.classification());
        }

        private String scopeId(ScopeKind kind, UrlSpec spec, boolean slug) {
            return switch (spec.tenant()) {
                case MISSING -> slug ? NO_SUCH_SLUG : String.valueOf(NO_SUCH_ID);
                case C -> slug ? f.slugC() : String.valueOf(f.idC());
                case B -> kind == ScopeKind.TEAM
                        ? (slug ? slugOf("teams", f.teamB()) : String.valueOf(f.teamB()))
                        : (slug ? slugOf("organizations", f.orgB()) : String.valueOf(f.orgB()));
                case A -> publicRow() ? resources.publicScope(kind, slug) : kind == ScopeKind.TEAM
                        ? (slug ? f.teamASlug() : String.valueOf(f.teamA()))
                        : (slug ? f.orgASlug() : String.valueOf(f.orgA()));
            };
        }

        /** {@code {scopeType}} などスコープ種別を値で受ける引数。列挙は TEAM／ORGANIZATION、文字列は teams／organizations（クエリは TEAM／ORGANIZATION）。 */
        private String genericToken(ScopeKind kind, Class<?> type, boolean query) {
            if (type.isEnum()) {
                for (Object c : type.getEnumConstants()) {
                    String n = ((Enum<?>) c).name();
                    if (kind == ScopeKind.TEAM ? n.equalsIgnoreCase("TEAM") : n.equalsIgnoreCase("ORGANIZATION") || n.equalsIgnoreCase("ORG")) {
                        return n;
                    }
                }
                return ((Enum<?>) type.getEnumConstants()[0]).name();
            }
            if (query) {
                return kind == ScopeKind.TEAM ? "TEAM" : "ORGANIZATION";
            }
            return kind == ScopeKind.TEAM ? "teams" : "organizations";
        }
    }

    /** 実在するチーム・組織の ID／slug を入れられるパス変数の型（TeamScopeId・OrgScopeId の Converter は数値 ID と slug の両方を受ける）。 */
    static boolean isRealizableScopeType(Class<?> type) {
        return isIntegral(type) || type == String.class
                || type == com.mannschaft.app.config.TeamScopeId.class || type == com.mannschaft.app.config.OrgScopeId.class;
    }

    /**
     * {@code {scopeId}} を slug で受ける Controller か（統合隊で追加）。{@code SurveyController} は {@code {scopeId}} を slug として
     * {@code TeamService#resolveTeamId(slug)} で引き直すので、数値 ID では 404 TEAM_001 になり認可に届かない。
     */
    private static boolean slugScopeId(MethodParameter param) {
        return param != null && param.getContainingClass() == com.mannschaft.app.survey.controller.SurveyController.class;
    }

    /** 資源の値が引数の型に束縛できるか（束縛できない値は認可に届かず 400 になるので使わない）。 */
    private static boolean fitsType(Class<?> type, String value) {
        if (isIntegral(type)) {
            return value.matches("\\d+");
        }
        if (type == UUID.class) {
            try {
                UUID.fromString(value);
                return true;
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        return !type.isEnum();
    }

    private static boolean isIntegral(Class<?> type) {
        return type == Long.class || type == long.class || type == Integer.class || type == int.class
                || type == Short.class || type == short.class;
    }

    // =====================================================================
    // 報告と判定
    // =====================================================================

    private void report(Run run) throws IOException {
        Result r = run.result();
        StringBuilder out = new StringBuilder();
        out.append("meta\tshard\t").append(shard()).append('\n');
        out.append("runid\t").append(RUN_ID).append('\t').append(shard()).append('\n');
        out.append("meta\trowsInShard\t").append(run.rowsInShard()).append('\n');
        out.append("meta\trowsPatrolled\t").append(r.rows).append('\n');
        out.append("meta\trowsUnmapped\t").append(r.rowsUnmapped).append('\n');
        out.append("meta\tcalls\t").append(r.calls).append('\n');
        out.append("meta\twritesCalled\t").append(r.writesCalled).append('\n');
        out.append("meta\twritesNotCalled\t").append(r.writesNotCalled).append('\n');
        out.append("meta\texistenceTargets\t").append(r.existenceTargets).append('\n');
        out.append("meta\texistenceMatched\t").append(r.existenceMatched).append('\n');
        out.append("meta\tconfusionTargets\t").append(r.confusionTargets).append('\n');
        out.append("meta\tconfusionCalls\t").append(r.confusionCalls).append('\n');
        out.append("meta\tconfusionSkippedMixed\t").append(r.confusionSkippedMixed).append('\n');
        out.append("meta\tmillis\t").append(run.millis()).append('\n');
        out.append("timing\tjvmUptimeAtStart\t1\t").append(run.jvmUptimeAtStart()).append('\n');
        synchronized (FIXTURES) {
            Long fm = FIXTURE_MILLIS.get(shard());
            if (fm != null) {
                out.append("timing\tfixture.build\t1\t").append(fm).append('\n');
            }
        }
        run.timings().forEach((k, a) -> out.append("timing\t").append(k).append('\t').append(a[0]).append('\t').append(a[1]).append('\n'));
        out.append("meta\tclientCalls\t").append(run.clientCalls()).append('\n');
        out.append("meta\twriteRestores\t").append(r.writeRestores).append('\n');
        out.append("meta\twriteControlsCalled\t").append(r.writeControlsCalled).append('\n');
        out.append("meta\twriteControlsSucceeded\t").append(r.writeControlsSucceeded).append('\n');
        out.append("runinfo\t").append(shard()).append('\t').append("serial=").append(run.serial()).append('\t')
                .append("pid=").append(ProcessHandle.current().pid()).append('\t').append("teamA=").append(run.teamA()).append('\n');
        r.coverage.forEach((inv, a) -> out.append("coverage\t").append(inv).append('\t').append(a[0]).append('\t').append(a[1]).append('\n'));
        r.skips.forEach((inv, m) -> m.forEach((reason, n) -> out.append("skip\t").append(inv).append('\t').append(reason).append('\t').append(n).append('\n')));
        r.censusByClass.forEach((cls, m) -> m.forEach((k, n) -> out.append("census\t").append(cls).append('\t').append(k).append('\t').append(n).append('\n')));
        r.censusBySubject.forEach((s, m) -> m.forEach((k, n) -> out.append("subject\t").append(s).append('\t').append(k).append('\t').append(n).append('\n')));
        r.reach.forEach((cls, a) -> out.append("reach\t").append(cls).append('\t').append(a[0]).append('\t').append(a[1]).append('\n'));
        r.uncontrolled.forEach(u -> out.append("uncontrolled\t").append(u.method()).append('\t').append(u.path()).append('\t')
                .append(u.classification()).append('\t').append(u.kind()).append('\t').append(u.evidence()).append('\n'));
        appendResourceReport(out, r);
        r.violations.values().forEach(v -> out.append("violation\t").append(v.key()).append('\t').append(v.evidence()).append('\n'));
        run.rowCountChanges().forEach((t, n) -> out.append("rowchange\t").append(t).append('\t').append(n).append('\n'));
        // 第2段・主体隊: 観測（AC-18）、子資源の検査から外した行（AC-12）、DELEGATED 行の ADMIN の応答と権限の seed（前後比較）
        r.observations.forEach((s, byClass) -> byClass.forEach((cls, m) -> m.forEach((k, n) -> out.append("observe\t").append(s)
                .append('\t').append(cls).append('\t').append(k).append('\t').append(n).append('\n'))));
        r.observed2xx.forEach(o -> out.append("observe2xx\t").append(o).append('\n'));
        r.childExcluded.forEach((k, n) -> out.append("childExcluded\t").append(k).append('\t').append(n).append('\n'));
        r.adminDelegated.forEach(a -> out.append("adminDelegated\t").append(a).append('\n'));
        synchronized (SEED_COUNTS) {
            PatrolPermissionSeed.Counts c = SEED_COUNTS.get("first");
            if (c != null) {
                out.append("seed\tpermissions\t").append(c.permissionsBefore()).append('\t').append(c.permissionsAfter()).append('\n');
                out.append("seed\trole_permissions\t").append(c.rolePermissionsBefore()).append('\t').append(c.rolePermissionsAfter())
                        .append('\n');
                out.append("seed\trolePermissionsSeeded\t").append(c.rolePermissionsSeeded()).append('\n');
            }
        }
        // 完了の印（集計は、これが無い報告＝巡回の途中で落ちた shard を赤にする。AC-21）
        out.append("end\t").append(shard()).append('\n');
        Files.createDirectories(Paths.get(OUT_DIR));
        Files.writeString(Paths.get(OUT_DIR, "report-shard" + shard() + ".tsv"), out.toString(), StandardCharsets.UTF_8);
        if (isRegenerate()) {
            Map<String, String> old = PatrolLedger.load();
            List<String> ledgerLines = new ArrayList<>();
            ledgerLines.add("#runid\t" + RUN_ID + "\t" + shard());
            ledgerLines.addAll(PatrolLedger.format(r.violations, old));
            // 改行は OS に依らず LF に固定する（Files.write(List) は Windows で CRLF になる。報告 report-shard と同じ LF にそろえ、
            // 生成した OS で台帳の中身が変わらないようにする。集計は CRLF も読めるが、出力の正本は 1 つの形にしておく。Codex 2回目の検分の指摘2）
            Files.writeString(Paths.get(OUT_DIR, "ledger-shard" + shard() + ".tsv"), String.join("\n", ledgerLines) + "\n",
                    StandardCharsets.UTF_8);
        }
        System.out.printf("[authz-patrol shard%d] 対象 %d 行 / 要求 %d 件 / %d ms%n  応答の分類(区分別): %s%n  違反 %d 件、正常対照の到達(区分別 [対象,成立]): %s%n",
                shard(), r.rows, r.calls, run.millis(), r.censusByClass, r.violations.size(),
                r.reach.entrySet().stream().map(e -> e.getKey() + Arrays.toString(e.getValue())).collect(Collectors.joining(" ")));
        System.out.printf("[authz-patrol shard%d] 所要の内訳（フェーズ=[回数, ms]）: JVM 起動から %d ms / 準備 %s ms / %s%n", shard(),
                run.jvmUptimeAtStart(), FIXTURE_MILLIS.get(shard()), run.timings().entrySet().stream()
                        .map(e -> e.getKey() + "=" + Arrays.toString(e.getValue())).collect(Collectors.joining(" ")));
    }

    /** 資源隊の報告: 作れた資源の数・作れなかった種別（未対応。AC-11）・未到達の GET の理由区分（AC-10）。 */
    private void appendResourceReport(StringBuilder out, Result r) throws IOException {
        PatrolResources res = resourcesOf(ensureFixture());
        if (res != null) {
            res.madeCounts().forEach((k, n) -> out.append("resource\t").append(k).append('\t').append(n).append('\n'));
            res.unsupported().forEach((k, why) -> out.append("unsupported\t").append(k).append('\t').append(why).append('\n'));
        }
        Map<String, PatrolRow> byKey = PatrolRow.loadClassification().stream().collect(Collectors.toMap(PatrolRow::key, row -> row));
        for (PatrolEngine.Uncontrolled u : r.uncontrolled) {
            if (u.classification().contains("/")) {
                continue; // 書き込みの正常対照・個別契約（到達率の分母ではない）
            }
            PatrolRow row = byKey.get(u.method() + "\t" + u.path());
            List<String> unresolved = row == null || res == null ? null : PatrolResourceValues.unresolvedVars(res, row);
            PatrolReachReason reason = row == null ? PatrolReachReason.RESOURCE_UNSUPPORTED
                    : PatrolReachReason.classify(row, u.kind(), u.evidence(), unresolved);
            out.append("unreached\t").append(u.classification()).append('\t').append(u.method()).append('\t').append(u.path())
                    .append('\t').append(reason.label()).append('\t').append(u.kind()).append('\t').append(u.evidence()).append('\n');
        }
    }

    /** 2 回の実行で片方にだけある違反と、その証拠（AC-1 の失敗の調べ用）。 */
    private static String violationDiff(Run first, Run again) {
        StringBuilder sb = new StringBuilder();
        first.result().violations.forEach((k, v) -> {
            if (!again.result().violations.containsKey(k)) {
                sb.append("[1回目だけ] ").append(k).append(' ').append(v.evidence()).append("; ");
            }
        });
        again.result().violations.forEach((k, v) -> {
            if (!first.result().violations.containsKey(k)) {
                sb.append("[作り直しだけ] ").append(k).append(' ').append(v.evidence()).append("; ");
            }
        });
        return sb.toString();
    }

    static boolean isRegenerate() {
        String v = System.getenv(REGENERATE_ENV);
        return v != null && !v.isBlank() && !"0".equals(v) && !"false".equalsIgnoreCase(v);
    }

    private void assertLedger(Set<String> invariants) throws IOException {
        Run run = run();
        if (isRegenerate()) {
            return; // 再生成モード: 台帳を書き出して終わる（突き合わせない）
        }
        Set<String> classificationKeys = PatrolRow.loadClassification().stream().map(PatrolRow::key).collect(Collectors.toSet());
        Map<String, String> ledger = PatrolLedger.load();
        Set<String> actual = run.result().violations.keySet();
        java.util.function.Predicate<String> scope = key -> PatrolLedger.shardOfKey(key) == shard()
                && invariants.contains(key.substring(key.lastIndexOf('\t') + 1));
        PatrolLedger.Diff diff = PatrolLedger.compare(actual, ledger, classificationKeys, scope);
        assertThat(diff.unexpected())
                .as("例外台帳 %s に無い違反（新しい欠陥。直すか、確かめた上で台帳へ載せる）。不変条件 %s、shard %d", PatrolLedger.LEDGER, invariants, shard())
                .isEmpty();
        assertThat(diff.fixed())
                .as("台帳にあるのに今回は出なかった行（直った。台帳から消す）。不変条件 %s、shard %d", invariants, shard())
                .isEmpty();
        assertThat(diff.gone())
                .as("台帳にあるのに分類台帳から消えた行（台帳から消す）。不変条件 %s、shard %d", invariants, shard())
                .isEmpty();
    }

    // =====================================================================
    // 受け入れ条件ごとの試験
    // =====================================================================

    @Test
    @DisplayName("前提: この shard の全行を、実コンテキストの Controller のメソッドに引けている（引けない行は巡回できない）")
    void 前提_全行のハンドラが引ける() throws IOException {
        Run run = run();
        assertThat(run.result().unmappedKeys)
                .as("分類台帳の行を受ける Controller のメソッドを実コンテキストで引けない（分類台帳か Mapping のずれ）")
                .isEmpty();
        assertThat(run.rowsInShard()).as("この shard の対象行").isPositive();
    }

    @Test
    @DisplayName("回帰: TeamScopeId・OrgScopeId・teamPublicId／orgPublicId のスコープ変数は、実在値・不在値・種別取り違えの URL を生成できる（検査を黙って省かない）")
    void url生成_実在スコープを作れる() throws IOException {
        Fixture f = ensureFixture();
        RealUrls urls = new RealUrls(f);
        Map<String, PatrolRow> rows = PatrolRow.loadClassification().stream()
                .collect(Collectors.toMap(PatrolRow::key, r -> r));
        // TeamScopeId を受ける（Converter が数値 ID と slug の両方を受ける）
        PatrolRow schedules = rows.get("GET\t/api/v1/teams/{teamPublicId}/schedules");
        assertThat(schedules).isNotNull();
        assertThat(urls.url(schedules, UrlSpec.real())).contains("/teams/");
        assertThat(urls.url(schedules, UrlSpec.missing())).as("不在側").isNotNull().contains(NO_SUCH_SLUG);
        assertThat(urls.url(schedules, new UrlSpec(Tenant.C, ScopeKind.TEAM))).as("種別取り違え").isNotNull().contains(f.slugC());
        assertThat(urls.shape(schedules).team()).isTrue();
        // ダッシュボードの publicId は slug で解決される
        PatrolRow dash = rows.get("GET\t/api/v1/dashboard/team/{teamPublicId}");
        PatrolRow dashAction = rows.get("GET\t/api/v1/dashboard/team/{teamPublicId}/action-required");
        PatrolRow orgDash = rows.get("GET\t/api/v1/dashboard/organization/{orgPublicId}");
        PatrolRow orgAction = rows.get("GET\t/api/v1/dashboard/organization/{orgPublicId}/action-required");
        assertThat(urls.url(dash, UrlSpec.real())).endsWith("/dashboard/team/" + f.teamASlug());
        assertThat(urls.url(dashAction, UrlSpec.real())).contains("/dashboard/team/" + f.teamASlug() + "/");
        assertThat(urls.url(orgDash, UrlSpec.real())).endsWith("/dashboard/organization/" + f.orgASlug());
        assertThat(urls.url(orgAction, UrlSpec.real())).contains("/dashboard/organization/" + f.orgASlug() + "/");
        for (PatrolRow r : List.of(dash, dashAction, orgDash, orgAction)) {
            assertThat(urls.shape(r).any()).as(r.key()).isTrue();
            assertThat(urls.url(r, UrlSpec.missing())).as(r.key() + " 不在側").isNotNull();
            assertThat(urls.url(r, new UrlSpec(Tenant.C, ScopeKind.TEAM))).as(r.key() + " 取り違え").isNotNull();
        }
        // スコープの存在秘匿の比較側は、親スコープだけを不在にし、子資源（surveyId）は実在側と同じ値（指摘2）
        PatrolRow respondents = rows.get("GET\t/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}/respondents");
        String realUrl = urls.url(respondents, UrlSpec.real());
        String scopeMissing = urls.url(respondents, UrlSpec.missingScope());
        assertThat(scopeMissing).as("親スコープは不在").isNotEqualTo(realUrl);
        assertThat(scopeMissing.substring(scopeMissing.indexOf("/surveys/"))).as("子資源は実在側と同じ")
                .isEqualTo(realUrl.substring(realUrl.indexOf("/surveys/")));
    }

    @Test
    @DisplayName("AC-1・AC-3 同じ JVM で試験データを新しい ID で作り直して再実行しても、違反集合と発行した要求数が同じで、ID は先の実行と重ならず、巡回が作った行は残らない")
    void ac1_同一JVMで作り直して再実行しても同じ() throws Exception {
        Run first = run();
        Map<String, Long> before = PatrolSandbox.rowCounts(jdbc);
        Run again = runFresh();
        Map<String, Long> after = PatrolSandbox.rowCounts(jdbc);
        assertThat(again.serial()).as("使い回しでなく、実際に巡回をやり直している").isGreaterThan(first.serial());
        assertThat(again.clientCalls()).as("発行した要求数").isPositive().isEqualTo(first.clientCalls());
        assertThat(again.result().violations.keySet()).as(() -> "違反集合（差の証拠: " + violationDiff(first, again) + "）")
                .isEqualTo(first.result().violations.keySet());
        assertThat(again.teamA()).as("作り直したチーム A の ID は、先の実行（後始末前）と重ならない").isNotEqualTo(first.teamA());
        assertThat(after).as("作り直した巡回が作った行は、後始末のあと 1 行も残らない（error_reports を含む全テーブルの行数が同じ）")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("合成 Controller が通常のコンテキストに載っていない（/synthetic/ のエンドポイントが無い）")
    void 合成エンドポイントが載っていない() {
        assertThat(handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(i -> i.getPatternValues().stream()).filter(p -> p.startsWith("/synthetic/"))).isEmpty();
    }

    @Test
    @DisplayName("検査を飛ばした行を理由別に数える: 不変条件ごとの「対象／検査／飛ばした」を出力し、飛ばした行は合格に数えない")
    void 検査の網羅を数える() throws IOException {
        Run run = run();
        StringBuilder sb = new StringBuilder();
        run.result().coverage.forEach((inv, a) -> sb.append(String.format("%n  %s: 対象 %d / 検査 %d / 飛ばした %d %s", inv, a[0], a[1],
                a[0] - a[1], run.result().skips.getOrDefault(inv, Map.of()))));
        System.out.printf("[authz-patrol shard%d] 不変条件ごとの網羅:%s%n", shard(), sb);
        for (Map.Entry<String, int[]> e : run.result().coverage.entrySet()) {
            int skipped = run.result().skips.getOrDefault(e.getKey(), Map.of()).values().stream().mapToInt(Integer::intValue).sum();
            assertThat(e.getValue()[1] + skipped).as("%s: 検査した行 + 飛ばした行 = 対象行（黙って省いた行がない）", e.getKey())
                    .isEqualTo(e.getValue()[0]);
        }
    }

    @Test
    @DisplayName("AC-8 応答を成功・認可拒否・入力不正・ハンドラ未解決・5xx に分けて集計し、5xx（と未処理例外）は台帳にあるものだけ")
    void ac8_5xxの集計() throws IOException {
        Run run = run();
        int sum = run.result().censusByClass.values().stream().flatMap(m -> m.values().stream()).mapToInt(Integer::intValue).sum();
        assertThat(sum).as("全要求がいずれかの分類に入る（行単位の未解決 %d 件を含む）", run.result().rowsUnmapped)
                .isEqualTo(run.result().calls + run.result().rowsUnmapped);
        assertLedger(Set.of("SERVER_5XX"));
    }

    @Test
    @DisplayName("AC-5 PUBLIC 以外で、未認証が 2xx を受けない")
    void ac5_未認証() throws IOException {
        assertLedger(Set.of("UNAUTH_2XX"));
    }

    @Test
    @DisplayName("AC-4 SCOPE_MEMBER／ADMIN／DELEGATED で、所属なし・別テナント ADMIN が 2xx を受けない（ADMIN 行の MEMBER、運営専用行のスコープ ADMIN も）")
    void ac4_所属なしと別テナント() throws IOException {
        assertLedger(Set.of("OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX", "MEMBER_ON_ADMIN_2XX", "NON_SYSADMIN_2XX"));
    }

    @Test
    @DisplayName("AC-7 正常対照: GET の各対象で ADMIN（SELF は本人）が 2xx を受けられるかを区分ごとに出す。受けられない対象は「入力生成不能」で合格に数えない")
    void ac7_正常対照の到達率() throws IOException {
        Run run = run();
        StringBuilder sb = new StringBuilder();
        run.result().reach.forEach((cls, a) -> sb.append(String.format("%s: %d/%d (%.1f%%) ", cls, a[1], a[0],
                a[0] == 0 ? 0.0 : 100.0 * a[1] / a[0])));
        System.out.printf("[authz-patrol shard%d] 認可到達率（正常対照が成立した割合）: %s／入力生成不能 %d 件%n",
                shard(), sb, run.result().uncontrolled.size());
        // 到達率そのものは赤にしない（現状を数えるのが目的）。ただし集計が空なら巡回が空振りしている
        assertThat(run.result().reach).as("正常対照の集計").isNotEmpty();
        // 「成功なしだから安全」と数えない: 正常対照が成立しなかった対象は uncontrolled に積まれ、成立数 + 不能数 = 対象数
        int targets = run.result().reach.values().stream().mapToInt(a -> a[0]).sum();
        int reached = run.result().reach.values().stream().mapToInt(a -> a[1]).sum();
        assertThat(reached + run.result().uncontrolled.size()).isEqualTo(targets);
    }

    @Test
    @DisplayName("AC-6 存在秘匿: 別テナントの実在する ID／slug と存在しない ID／slug の応答（status・error.code・message）が一致する")
    void ac6_存在秘匿() throws IOException {
        assertLedger(Set.of("EXISTENCE_HIDING"));
    }

    @Test
    @DisplayName("AC-10 同じ数値 ID・同じ slug のチームと組織を取り違えた要求で 2xx が出ない")
    void ac10_種別の取り違え() throws IOException {
        assertLedger(Set.of("TYPE_CONFUSION_2XX"));
    }

    @Test
    @DisplayName("AC-13 書き込み系は拒否が期待される主体でだけ叩き、巡回の前後で全テーブルの行数が変わらない")
    void ac13_書き込みの前後で行数が変わらない() throws IOException {
        Run run = run();
        assertThat(run.result().writesCalled + run.result().writesNotCalled)
                .as("書き込み系を叩いた件数と、期待拒否主体がなく叩かなかった行数").isNotNegative();
        assertLedger(Set.of("WRITE_ROWS_CHANGED"));
    }

    @Test
    @DisplayName("第2段 AC-5 書き込み要求のたびに、巡回が作った資源の内容（行の集合とハッシュ）が変わらない（変わったら WRITE_STATE_CHANGED。変えた状態は要求前へ復元済み）")
    void ac5_書き込みで状態が変わらない() throws IOException {
        Run run = run();
        assertThat(run.result().writesCalled).as("状態比較は書き込み要求のたびに行う（書き込み要求を叩いている）").isPositive();
        assertLedger(Set.of("WRITE_STATE_CHANGED"));
    }

    @Test
    @DisplayName("AC-11 実測の違反集合が例外台帳と完全一致する（台帳に無い違反で赤、直ったのに台帳に残る行でも赤）")
    void ac11_例外台帳と完全一致() throws IOException {
        assertLedger(Set.of("UNAUTH_2XX", "OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX", "MEMBER_ON_ADMIN_2XX", "NON_SYSADMIN_2XX",
                "SERVER_5XX", "EXISTENCE_HIDING", "TYPE_CONFUSION_2XX", "WRITE_ROWS_CHANGED", "WRITE_STATE_CHANGED",
                "SUPPORTER_ON_ADMIN_2XX", "GUEST_ON_ADMIN_2XX", PatrolEngine.DEPUTY_WITHOUT_PERMISSION, PatrolEngine.CHILD_EXISTENCE_HIDING,
                PatrolEngine.CHILD_CROSS_TENANT, PatrolEngine.CONTRACT_DENY_2XX, PatrolEngine.CONTRACT_ALLOW_DENIED));
    }

    // ---- 第2段・主体隊（CMP-261216-0851） ----------------------------------

    @Autowired
    private com.mannschaft.app.common.AccessControlService accessControlService;

    @Test
    @DisplayName("第2段 権限の seed: roles・permissions・role_permissions が本番（baseline＋以後の V）と同じ名前の組で入っている")
    void 権限のseedが本番と同じ() {
        ensureFixture();
        PatrolPermissionSeed.Source src = PatrolPermissionSeed.source();
        assertThat(src.permissions()).as("baseline の permissions").hasSizeGreaterThan(40);
        assertThat(src.grants()).as("baseline の role_permissions").isNotEmpty();
        assertThat(src.laterStatementCount()).as("baseline より後の V の権限の文（V288・V293 など）").isPositive();
        List<String> names = jdbc.queryForList("SELECT name FROM permissions", String.class);
        assertThat(names).containsAll(src.permissions().stream().map(PatrolPermissionSeed.Permission::name).toList())
                .contains("MANAGE_CHARTS");
        if (!PatrolPermissionSeed.rolePermissionsDisabled()) {
            // baseline の既定付与のうち、後の V が取り下げたもの（CMP-261224-1218）は「行が無い」ことを確かめる
            for (PatrolPermissionSeed.Grant g : src.grants()) {
                boolean revoked = "DEPUTY_ADMIN".equals(g.role()) && "MANAGE_CONTENT".equals(g.permission());
                Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id WHERE r.name = ? AND p.name = ? AND rp.is_default = ?",
                        Integer.class, g.role(), g.permission(), g.isDefault());
                assertThat(n).as("role_permissions %s", g).isEqualTo(revoked ? 0 : 1);
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions rp JOIN roles r ON r.id = rp.role_id "
                    + "JOIN permissions p ON p.id = rp.permission_id WHERE r.name = 'DEPUTY_ADMIN' AND rp.is_default = 1 "
                    + "AND p.name IN ('MANAGE_CONTENT', 'SEND_NOTIFICATION')", Integer.class))
                    .as("B 型の DEPUTY_ADMIN の is_default=1 は SEND_NOTIFICATION だけ（契約隊 §2.1・CMP-261224-1218）").isEqualTo(1);
        }
    }

    @Test
    @DisplayName("第2段 AC-14 SUPPORTER（memberships のみ）と GUEST（user_roles のみ）の実効ロールが SUPPORTER・GUEST、DEPUTY の 2 人は DEPUTY_ADMIN")
    void ac14_追加主体の実効ロール() {
        Fixture f = ensureFixture();
        PatrolPrincipals p = PatrolPrincipals.of(f.teamA());
        Map<String, Long> scopes = Map.of("TEAM", f.teamA(), "ORGANIZATION", f.orgA());
        scopes.forEach((type, scopeId) -> {
            assertThat(accessControlService.resolveEffectiveRoleName(p.supporter, scopeId, type)).as("SUPPORTER %s", type)
                    .isEqualTo("SUPPORTER");
            assertThat(accessControlService.resolveEffectiveRoleName(p.guest, scopeId, type)).as("GUEST %s", type)
                    .isEqualTo("GUEST");
            assertThat(accessControlService.resolveEffectiveRoleName(p.deputy, scopeId, type)).isEqualTo("DEPUTY_ADMIN");
            assertThat(accessControlService.resolveEffectiveRoleName(p.deputyDelegated, scopeId, type)).isEqualTo("DEPUTY_ADMIN");
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND role_kind = 'MEMBER'", Integer.class,
                p.supporter)).as("SUPPORTER に MEMBER 行がない").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ?", Integer.class, p.guest))
                .as("GUEST は memberships を持たない").isZero();
    }

    @Test
    @DisplayName("第2段 AC-15 ADMIN 区分の行で SUPPORTER・GUEST が 2xx を受けない（読み・書き）")
    void ac15_サポーターとゲストのADMIN行() throws IOException {
        assertLedger(Set.of("SUPPORTER_ON_ADMIN_2XX", "GUEST_ON_ADMIN_2XX"));
    }

    @Test
    @DisplayName("第2段 AC-16 DELEGATED 区分: ①委譲権限つき DEPUTY の正常対照、②代替経路、③権限なし DEPUTY の 2xx は違反（①不成立の行は拒否に数えない）")
    void ac16_委譲() throws IOException {
        Run run = run();
        StringBuilder sb = new StringBuilder();
        run.result().reach.forEach((k, a) -> {
            if (k.startsWith("DELEGATED")) {
                sb.append(String.format("%s: %d/%d ", k, a[1], a[0]));
            }
        });
        System.out.printf("[authz-patrol shard%d] DELEGATED の到達: %s%n", shard(), sb);
        int[] cov = run.result().coverage.get(PatrolEngine.DEPUTY_WITHOUT_PERMISSION);
        if (cov != null) {
            int skipped = run.result().skips.getOrDefault(PatrolEngine.DEPUTY_WITHOUT_PERMISSION, Map.of()).values().stream()
                    .mapToInt(Integer::intValue).sum();
            assertThat(cov[1] + skipped).as("③ 検査 + 飛ばした = 対象").isEqualTo(cov[0]);
        }
        assertLedger(Set.of(PatrolEngine.DEPUTY_WITHOUT_PERMISSION));
    }

    @Test
    @DisplayName("第2段 AC-12 子資源の存在秘匿（要の行だけ。不要・未確認の行は理由別に外す）")
    void ac12_子資源の存在秘匿() throws IOException {
        Run run = run();
        System.out.printf("[authz-patrol shard%d] 子資源の検査から外した行（要否・資源種別）: %s%n", shard(), run.result().childExcluded);
        assertLedger(Set.of(PatrolEngine.CHILD_EXISTENCE_HIDING));
    }

    @Test
    @DisplayName("第2段 AC-13 子資源の越境: 自テナントの親スコープに他テナントの子資源 ID を差し込んだ要求が、不在の子と同じ拒否になる")
    void ac13_子資源の越境() throws IOException {
        assertLedger(Set.of(PatrolEngine.CHILD_CROSS_TENANT));
    }

    @Test
    @DisplayName("第2段 AC-17 個別契約 B4・T6・T12（有効な本文・実在資源。拒否は 403 か契約どおりの秘匿 404）")
    void ac17_個別契約() throws IOException {
        assertLedger(Set.of(PatrolEngine.CONTRACT_DENY_2XX, PatrolEngine.CONTRACT_ALLOW_DENIED));
    }

    @Test
    @DisplayName("第2段 AC-18 SCOPE_MEMBER・PUBLIC の GET を SUPPORTER・GUEST で叩いた応答を観測として記録する（違反にしない）")
    void ac18_観測() throws IOException {
        Run run = run();
        System.out.printf("[authz-patrol shard%d] SUPPORTER・GUEST の観測: %s（2xx %d 件）%n", shard(), run.result().observations,
                run.result().observed2xx.size());
        long targets = PatrolShards.rowsOf(PatrolRow.loadClassification(), shard()).stream()
                .filter(r -> r.isRead() && List.of("SCOPE_MEMBER", "PUBLIC").contains(r.classification()))
                .filter(r -> !run.result().unmappedKeys.contains(r.key())).count();
        int observed = run.result().observations.values().stream().flatMap(m -> m.values().stream())
                .flatMap(m -> m.values().stream()).mapToInt(Integer::intValue).sum();
        assertThat(observed).as("観測数 = 対象行（URL を作れた行）× 2 主体").isEqualTo(2 * targets);
    }
}
