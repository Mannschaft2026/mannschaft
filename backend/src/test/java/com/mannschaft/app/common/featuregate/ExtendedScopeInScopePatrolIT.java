package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.maintenance.MaintenanceModeFixture;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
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
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 閉鎖中（閉鎖キー OFF）の範囲内 API 巡回 IT（戦役 CMP-261201-2347、陣 A3-0。陣 A3 の受け入れ条件 (d) の API 側）。
 *
 * <h2>何を固めるか</h2>
 * <p>閉鎖キー {@value ExtendedScopeGate#CLOSURE_KEY} を OFF にした実コンテキストで、<b>範囲内の画面が叩く GET の API</b>
 * （{@code docs/features/early_release/scope-in-screen-apis.tsv}。FE の画面→コンポーネント→composable→API→BE の
 * Controller を機械抽出したもの。生成は {@code extract_screen_api_deps.py --tsv --out <path>}。範囲内の画面は陣 A4-0 のページ棚卸しの正本
 * {@code scope-in-routes.txt} に従う。{@code scope-out-routes.txt} の画面は A4-1 がルートごと閉じるので巡回しない）を、権限ありのユーザー
 * （対象チーム・組織の ADMIN。{@code /api/v1/system-admin/**}・{@code /api/v1/admin/**} は SYSTEM_ADMIN）で 1 本ずつ叩き、
 * <b>5xx と 403 {@code FEATURE_GATE_001} が 0 件</b>であることを確かめる。範囲内の画面が閉鎖中に壊れない・
 * 「提供していない」で埋まらないことの API 側の裏付けである（画面側の Playwright 巡回は陣 A4）。</p>
 *
 * <h2>既知の失敗は台帳で管理する（{@code @Disabled} にしない）</h2>
 * <p>いま落ちる行（範囲内画面が範囲外 API を叩いている、範囲内 API が閉鎖中に 5xx になる 等）は、行ごとに直す陣を紐付けて
 * {@value #LEDGER} に載せる。閉鎖と無関係に試験環境の制約で 5xx になる行（試験スキーマに無いビュー、外部 SDK の接続先）は
 * 陣の代わりに {@code ENV} と理由を書く（5xx に限る。閉鎖の 403 は ENV にできない）。本試験は<b>実測の失敗集合と台帳の完全一致</b>を求める（既存の凍結台帳
 * {@code api_gate_declaration_freeze.txt}（{@code ApiGateDeclarationGuardTest}）と同じ流儀）。</p>
 * <ul>
 *   <li>台帳に無い失敗が出たら赤（新しい退行）。</li>
 *   <li>台帳にあるのに通った行は赤（直した陣は台帳からその行を消す。消せば以後は green が必須になる）。</li>
 *   <li>台帳にあるのに入力 TSV から消えた行も赤（FE が呼ばなくなった・範囲内へ編入した等。台帳から消す）。</li>
 * </ul>
 *
 * <h2>何を叩くか（パス変数・必須クエリの埋め方）</h2>
 * <p>{@code teams/{x}} の変数はこの試験のチーム（slug を名乗る変数は slug、それ以外は ID）、{@code organizations/{x}} は組織、
 * {@code {scopeType}}・{@code {scope}} は {@code teams}、{@code {scopeId}} はチーム ID、{@code {userId}} 系は自分、
 * それ以外の ID は存在しない値（{@value #NO_SUCH_ID}。UUID 型の変数は {@value #NO_SUCH_UUID}）、文字列の変数は
 * {@value #NO_SUCH_TOKEN}。<b>必須の {@code @RequestParam}</b>（{@code required} で既定値なし）は、実コンテキストの
 * {@link RequestMappingHandlerMapping} からその GET を受ける Controller のメソッドを引き、引数の名前と型から
 * ダミー値で埋める（{@code organizationId}・{@code teamId}・{@code scopeId} はこの試験の組織・チーム、スコープ種別は
 * {@code TEAM}、日付は今日、列挙は {@code TEAM} か先頭の定数 等。{@link #queryDummy}）。必須クエリの欠落は引数束縛で 400 になり、
 * 閉鎖判定（{@link FeatureGateAspect}。Controller のメソッドに掛かる）より前に止まるため、埋めないと閉鎖を観測できない。
 * 存在しない対象の 404・業務上の 400・403 は合格（巡回の観点は 5xx と閉鎖の 403 だけ）。</p>
 *
 * <h2>範囲外の GET は閉鎖の 403 を観測するか、観測不能と明示する</h2>
 * <p>入力の {@code scope=out} の GET は、台帳の {@code FEATURE_GATE_001} 行か、観測不能リスト {@value #UNOBSERVABLE}
 * （ダミー値でも閉鎖判定まで届かない理由を書く）の<b>どちらかに必ず載る</b>ことを求める（黙って合格にしない）。
 * 観測不能リストの行が閉鎖の 403 を返すようになったら赤（台帳へ移す）。結果は範囲内／外ごとに status の件数を
 * ログ（{@code [A3-0 巡回]}）へ出し、範囲内の GET が 2xx に届かない行（400・404・業務の 403 等）も列挙する（巡回が業務処理の奥まで
 * 届いていない行。限界は {@code docs/features/early_release/inventory.md} (f) と README に書く）。</p>
 *
 * <h2>構成キーを増やさない（規約31）</h2>
 * <p>override を一切置かず、基底 {@link AbstractMySqlIntegrationTest} の共有コンテキストに乗る（{@code ExtendedScopeClosureIT}
 * と同じ構成）。閉鎖 OFF は {@link ExtendedScopeClosed} 札（全体の TestExecutionListener が解釈）で表す。</p>
 *
 * <h2>後始末</h2>
 * <p>GET でも初回参照時に既定行を作る API がある（設定・既読位置など）。この試験で作った利用者・チーム・組織を指す行を、
 * {@code user_id}・{@code team_id}・{@code organization_id}・{@code (scope_type, scope_id)} 列を持つ全テーブルから消す
 * （ID はこの試験専用。固定の利用者 ID と、この試験が作ったチーム・組織の自動採番 ID だけを対象にする）。</p>
 */
@DisplayName("閉鎖中の範囲内 API 巡回（陣 A3-0）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@ExtendedScopeClosed
class ExtendedScopeInScopePatrolIT extends AbstractMySqlIntegrationTest {

    static final String INPUT = "docs/features/early_release/scope-in-screen-apis.tsv";
    static final String LEDGER = "src/test/resources/early_release/scope_in_patrol_known_failures.tsv";
    static final long NO_SUCH_ID = 999_999_999L;
    static final String NO_SUCH_TOKEN = "a3-0-patrol";
    static final String NO_SUCH_UUID = "00000000-0000-7000-8000-00000000a330";
    static final String UNOBSERVABLE = "src/test/resources/early_release/scope_in_patrol_unobservable.tsv";

    // 巡回結果の集計は標準出力へ出す（logback-test.xml の root は WARN で INFO が出ないため。テスト結果 XML の system-out に残る）
    private static final String BUCKET_GATE = "403(閉鎖)";
    /**
     * 列挙を String で受ける必須クエリに、FE が実際に送る値を入れる（名前は小文字・下線なし）。
     * 未定義の文字列を入れると {@code Enum.valueOf} の例外で 500 になる API があり（入力検証の不備。閉鎖とは別の課題）、
     * 巡回の観点（閉鎖中に範囲内画面の呼び出しが壊れないか）から外れるため、画面が送る値で叩く。
     */
    private static final Map<String, String> STRING_ENUM_HINTS = Map.of(
            "targettype", "THREAD"); // bulletin/reactions/summary（BulletinReactionService#getReactionSummary）

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final long SCOPE_ADMIN_ID = 926_120_501L;
    private static final long SYSTEM_ADMIN_ID = 926_120_502L;
    private static final String FIXTURE_SLUG_PREFIX = "a3-0-patrol-";
    private static final Pattern VAR = Pattern.compile("\\{([^}/]+)}");

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ExtendedScopeGate extendedScopeGate;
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
    private ApplicationContext context;

    /**
     * 本番・開発 DB と同じく、範囲内画面が使う機能別キーは有効にしておく（V187 の seed で全キー有効。試験スキーマは
     * Flyway の seed を流さないため行が無く、行の無いキーはフェイルクローズで閉じる）。巡回が観測したいのは閉鎖キー
     * （範囲外）による 403 だけで、seed 済みの機能別キーが行不在で閉じる 403 ではない。
     * 陣 A3-6 で範囲内へ編入した CareLink のうち見守り者一覧（{@code GET /api/v1/me/care-links/watchers}）は、
     * A1 より前からメソッド単位で {@code FEATURE_FAMILY_CARE_ENABLED} を宣言している。閉鎖キーは
     * {@link ExtendedScopeClosed} のまま OFF で、範囲外の family 機能はその閉鎖で閉じる（AND 評価）。
     */
    private static final String[] SEEDED_FEATURE_KEYS_USED_IN_SCOPE = {"FEATURE_FAMILY_CARE_ENABLED"};

    @BeforeEach
    void enableSeededFeatureKeys() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, SEEDED_FEATURE_KEYS_USED_IN_SCOPE);
    }

    /**
     * 稼働モードの正本の1行も、本番では migration（V310）が置く。試験スキーマには無く、無いままだと
     * {@code GET /api/v1/system-admin/maintenance-mode} が 500 になるため、同じ通常稼働の行を置く。
     */
    @BeforeEach
    void seedMaintenanceModeState() {
        new MaintenanceModeFixture(context).restoreNormal();
    }

    @BeforeEach
    void ensureFixture() {
        if (fixture != null) {
            return;
        }
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    @AfterAll
    static void cleanupFixture(@Autowired JdbcTemplate jdbc) {
        if (fixture == null) {
            return;
        }
        Fixture f = fixture;
        fixture = null;
        jdbc.execute((ConnectionCallback<Void>) con -> {
            try (Statement st = con.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    String users = SCOPE_ADMIN_ID + "," + SYSTEM_ADMIN_ID;
                    for (Map.Entry<String, Set<String>> t : tablesWithFixtureColumns(con).entrySet()) {
                        Set<String> cols = t.getValue();
                        List<String> conds = new ArrayList<>();
                        if (cols.contains("user_id")) {
                            conds.add("user_id IN (" + users + ")");
                        }
                        if (cols.contains("team_id")) {
                            conds.add("team_id = " + f.teamId());
                        }
                        if (cols.contains("organization_id")) {
                            conds.add("organization_id = " + f.orgId());
                        }
                        if (cols.contains("scope_type") && cols.contains("scope_id")) {
                            conds.add("(scope_type = 'TEAM' AND scope_id = " + f.teamId() + ")");
                            conds.add("(scope_type = 'ORGANIZATION' AND scope_id = " + f.orgId() + ")");
                        }
                        st.executeUpdate("DELETE FROM `" + t.getKey() + "` WHERE " + String.join(" OR ", conds));
                    }
                    st.executeUpdate("DELETE FROM users WHERE id IN (" + users + ")");
                    st.executeUpdate("DELETE FROM teams WHERE id = " + f.teamId());
                    st.executeUpdate("DELETE FROM organizations WHERE id = " + f.orgId());
                } finally {
                    st.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    private static Map<String, Set<String>> tablesWithFixtureColumns(java.sql.Connection con) throws java.sql.SQLException {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        try (Statement st = con.createStatement();
             var rs = st.executeQuery("SELECT c.table_name, c.column_name FROM information_schema.columns c "
                     + "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name "
                     + "WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE' "
                     + "AND c.column_name IN ('user_id','team_id','organization_id','scope_type','scope_id') "
                     + "ORDER BY c.table_name")) {
            while (rs.next()) {
                result.computeIfAbsent(rs.getString(1), k -> new LinkedHashSet<>()).add(rs.getString(2));
            }
        }
        result.values().removeIf(cols -> !(cols.contains("user_id") || cols.contains("team_id")
                || cols.contains("organization_id") || (cols.contains("scope_type") && cols.contains("scope_id"))));
        return result;
    }

    @Test
    @DisplayName("前提: 札のとおり閉鎖中で、ExtendedScopeGate も閉鎖を返す（範囲外 API と同じ判定）")
    void 閉鎖中であること() {
        assertThat(extendedScopeGate.isOpen()).isFalse();
        assertThat(extendedScopeGate.isClosed()).isTrue();
    }

    @Test
    @DisplayName("(A3-AC d) 範囲内画面が叩く GET を権限ありで巡回し、5xx と 403 FEATURE_GATE_001 の実測が既知の失敗台帳と完全一致する")
    void 範囲内画面が叩くGETは閉鎖中も5xxと閉鎖403を出さない() throws Exception {
        List<Row> rows = readInput();
        assertThat(rows).as("入力 %s に GET の行がある", INPUT).isNotEmpty();
        Map<String, LedgerEntry> ledger = readLedger();

        Map<String, HandlerMethod> handlers = getHandlers();

        Map<String, String> actual = new LinkedHashMap<>(); // key -> 観測（status と本文の先頭）
        Map<String, String> observed = new HashMap<>(); // path -> status の区分
        Map<String, Map<String, Integer>> census = new TreeMap<>(); // in/out -> 区分 -> 件数
        List<String> inScopeStuck = new ArrayList<>(); // 範囲内で 2xx に届かない（400・404・業務の 403 等。5xx は台帳で管理）
        List<String> noHandler = new ArrayList<>(); // Controller のメソッドを引けなかった行（必須クエリを埋められない）
        for (Row row : rows) {
            HandlerMethod handler = handlers.get(row.path());
            if (handler == null) {
                noHandler.add(row.path());
            }
            String url = fill(row.path(), handler);
            RequestPostProcessor who = isSystemAdminPath(row.path()) ? as(SYSTEM_ADMIN_ID, "SYSTEM_ADMIN")
                    : as(SCOPE_ADMIN_ID, "USER");
            String outcome;
            String evidence;
            String bucket;
            try {
                MvcResult result = mockMvc.perform(get(url).with(who)).andReturn();
                int status = result.getResponse().getStatus();
                String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
                evidence = status + " " + abbreviate(body);
                bucket = bucket(status, body);
                if (status >= 500) {
                    outcome = "5xx";
                } else if (body.contains(GATE_CODE)) {
                    outcome = GATE_CODE;
                } else {
                    outcome = null;
                }
            } catch (Exception e) {
                // MockMvc が例外を投げた＝ハンドラ外まで漏れた未処理例外。本番では 500 になる
                outcome = "5xx";
                bucket = "5xx";
                evidence = "例外 " + e.getClass().getSimpleName() + ": " + abbreviate(String.valueOf(e.getMessage()));
            }
            observed.put(row.path(), bucket);
            census.computeIfAbsent(row.scope(), k -> new TreeMap<>()).merge(bucket, 1, Integer::sum);
            if ("in".equals(row.scope()) && !"2xx".equals(bucket) && !"5xx".equals(bucket)) {
                inScopeStuck.add(bucket + "\t" + url + " → " + evidence);
            }
            if (outcome != null) {
                actual.put(LedgerEntry.key(row.method(), row.path(), outcome), url + " → " + evidence);
            }
        }
        System.out.printf("[A3-0 巡回] GET %d 本の status 区分（範囲内／外ごと）: %s%n", rows.size(), census);
        System.out.printf("[A3-0 巡回] 範囲内の GET で 2xx に届かない %d 本（400・404・業務の 403 等。巡回が業務処理の奥まで届いていない行）:%n%s%n",
                inScopeStuck.size(), String.join("\n", inScopeStuck));
        assertThat(noHandler)
                .as("入力の GET を受ける Controller のメソッドを実コンテキストで引けない（入力 %s の再生成漏れか、Mapping の連結の"
                        + "ずれ）", INPUT)
                .isEmpty();

        Set<String> inputKeys = new TreeSet<>();
        rows.forEach(r -> inputKeys.add(r.method() + "\t" + r.path()));

        List<String> unexpected = new ArrayList<>();
        for (Map.Entry<String, String> e : actual.entrySet()) {
            if (!ledger.containsKey(e.getKey())) {
                unexpected.add(e.getKey() + "\t" + e.getValue());
            }
        }
        List<String> fixed = new ArrayList<>();
        List<String> gone = new ArrayList<>();
        for (LedgerEntry entry : ledger.values()) {
            if (!inputKeys.contains(entry.method() + "\t" + entry.path())) {
                gone.add(entry.key() + "\t" + entry.camp());
            } else if (!actual.containsKey(entry.key())) {
                fixed.add(entry.key() + "\t" + entry.camp());
            }
        }

        assertThat(unexpected)
                .as("台帳 %s に無い失敗（新しい退行。直すか、直す陣を決めて台帳に載せる）。実測:%n%s", LEDGER,
                        String.join("\n", unexpected))
                .isEmpty();
        assertThat(fixed)
                .as("台帳にあるのに通った行（直した陣は台帳から消す。以後は green が必須になる）")
                .isEmpty();
        assertThat(gone)
                .as("台帳にあるのに入力 %s から消えた行（FE が呼ばなくなった・範囲内へ編入した等。台帳から消す）", INPUT)
                .isEmpty();

        // 範囲外の GET は「閉鎖の 403 を観測して台帳に載る」か「観測不能と明示する」のどちらか（黙って合格にしない）
        Map<String, UnobservableEntry> unobservable = readUnobservable();
        List<String> uncovered = new ArrayList<>();
        for (Row row : rows) {
            if ("out".equals(row.scope())
                    && !ledger.containsKey(LedgerEntry.key(row.method(), row.path(), GATE_CODE))
                    && !unobservable.containsKey(row.path())) {
                uncovered.add(row.path() + "\t" + row.camp() + "\t観測 " + observed.get(row.path()));
            }
        }
        Map<String, Row> outRows = new HashMap<>();
        rows.stream().filter(r -> "out".equals(r.scope())).forEach(r -> outRows.put(r.path(), r));
        List<String> staleUnobservable = new ArrayList<>();
        for (UnobservableEntry u : unobservable.values()) {
            if (!outRows.containsKey(u.path())) {
                staleUnobservable.add(u.path() + "\t入力の scope=out の GET に無い");
            } else if (BUCKET_GATE.equals(observed.get(u.path()))) {
                staleUnobservable.add(u.path() + "\t閉鎖の 403 を観測できるようになった（台帳の FEATURE_GATE_001 行へ移す）");
            } else if (ledger.containsKey(LedgerEntry.key(u.method(), u.path(), GATE_CODE))) {
                staleUnobservable.add(u.path() + "\t台帳と二重に載っている");
            }
        }
        System.out.printf("[A3-0 巡回] 範囲外の GET %d 本: 閉鎖の 403 を観測 %d 本、観測不能リスト %d 本%n", outRows.size(),
                outRows.keySet().stream().filter(p -> BUCKET_GATE.equals(observed.get(p))).count(), unobservable.size());
        assertThat(uncovered)
                .as("範囲外の GET が閉鎖の 403 にならず、観測不能リスト %s にも無い（閉鎖が漏れているか、ダミー値で閉鎖判定まで"
                        + "届かない。前者は閉鎖を直す、後者は理由を書いて観測不能リストに載せる）", UNOBSERVABLE)
                .isEmpty();
        assertThat(staleUnobservable).as("観測不能リスト %s の古い行", UNOBSERVABLE).isEmpty();
    }

    @Test
    @DisplayName("(台帳の形) 既知の失敗台帳の各行は、直す陣（A3-1〜A3-6・A4。試験環境の制約は ENV で 5xx に限る）と観測の種類を持つ")
    void 台帳の各行は直す陣を持つ() throws IOException {
        for (LedgerEntry entry : readLedger().values()) {
            assertThat(entry.camp()).as("%s の直す陣", entry.key()).matches("A3-[1-6]|A4|ENV");
            assertThat(entry.outcome()).as("%s の観測", entry.key()).isIn("5xx", GATE_CODE);
            if ("ENV".equals(entry.camp())) {
                // 試験環境の制約で再現できないものだけ。閉鎖の 403 を ENV で逃がさない
                assertThat(entry.outcome()).as("%s: ENV は 5xx に限る", entry.key()).isEqualTo("5xx");
            }
            assertThat(entry.reason()).as("%s の理由", entry.key()).isNotBlank();
        }
    }

    @Test
    @DisplayName("(台帳の陣) 台帳・観測不能リストの陣は入力 TSV の陣と一致する（ENV を除く。陣の付け替えは抽出スクリプト側で行う）")
    void 台帳の陣は入力の陣と一致する() throws IOException {
        Map<String, Row> input = new HashMap<>();
        readInput().forEach(r -> input.put(r.path(), r));
        List<String> mismatched = new ArrayList<>();
        for (LedgerEntry entry : readLedger().values()) {
            Row row = input.get(entry.path());
            if (row != null && !"ENV".equals(entry.camp()) && !row.camp().isEmpty() && !row.camp().equals(entry.camp())) {
                mismatched.add("台帳\t" + entry.path() + "\t台帳 " + entry.camp() + " / 入力 " + row.camp());
            }
        }
        for (UnobservableEntry u : readUnobservable().values()) {
            Row row = input.get(u.path());
            if (row != null && !row.camp().equals(u.camp())) {
                mismatched.add("観測不能\t" + u.path() + "\t観測不能 " + u.camp() + " / 入力 " + row.camp());
            }
            assertThat(u.reason()).as("%s の観測不能の理由", u.path()).isNotBlank();
        }
        assertThat(mismatched).as("陣が入力 %s と食い違う行", INPUT).isEmpty();
    }

    // =====================================================================
    // 入力・台帳
    // =====================================================================

    record Row(String method, String path, String scope, String pkg, String camp) {
    }

    record LedgerEntry(String method, String path, String outcome, String camp, String reason) {
        static String key(String method, String path, String outcome) {
            return method + "\t" + path + "\t" + outcome;
        }

        String key() {
            return key(method, path, outcome);
        }
    }

    record UnobservableEntry(String method, String path, String camp, String reason) {
    }

    static Map<String, UnobservableEntry> readUnobservable() throws IOException {
        Path path = Files.exists(Paths.get(UNOBSERVABLE)) ? Paths.get(UNOBSERVABLE) : Paths.get("backend").resolve(UNOBSERVABLE);
        Map<String, UnobservableEntry> result = new LinkedHashMap<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            assertThat(c).as("観測不能リストの列数（method / path / camp / reason）: %s", line).hasSize(4);
            assertThat(c[0]).as("観測不能リストは GET だけ: %s", line).isEqualTo("GET");
            UnobservableEntry entry = new UnobservableEntry(c[0], c[1], c[2], c[3]);
            assertThat(result.put(entry.path(), entry)).as("観測不能リストの重複行: %s", line).isNull();
        }
        return result;
    }

    static List<Row> readInput() throws IOException {
        List<Row> rows = new ArrayList<>();
        for (String line : Files.readAllLines(resolveFromRepoRoot(Paths.get(INPUT)), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if ("GET".equals(c[0])) {
                rows.add(new Row(c[0], c[1], c[2], c[3], c[5]));
            }
        }
        return rows;
    }

    static Map<String, LedgerEntry> readLedger() throws IOException {
        Path path = Files.exists(Paths.get(LEDGER)) ? Paths.get(LEDGER) : Paths.get("backend").resolve(LEDGER);
        Map<String, LedgerEntry> ledger = new LinkedHashMap<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            assertThat(c).as("台帳の列数（method / path / outcome / camp / reason）: %s", line).hasSize(5);
            LedgerEntry entry = new LedgerEntry(c[0], c[1], c[2], c[3], c[4]);
            assertThat(ledger.put(entry.key(), entry)).as("台帳の重複行: %s", line).isNull();
        }
        return ledger;
    }

    private static Path resolveFromRepoRoot(Path fromRepoRoot) {
        Path base = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 4 && base != null; i++, base = base.getParent()) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }

    // =====================================================================
    // パス変数
    // =====================================================================

    static boolean isSystemAdminPath(String path) {
        return path.startsWith("/api/v1/system-admin/") || path.startsWith("/api/v1/admin/");
    }

    /** 入力の path（BE の Mapping の連結）→ その GET を受ける Controller のメソッド（実コンテキストの登録から引く）。 */
    private Map<String, HandlerMethod> getHandlers() {
        Map<String, HandlerMethod> result = new HashMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
            Set<RequestMethod> methods = e.getKey().getMethodsCondition().getMethods();
            if (!methods.isEmpty() && !methods.contains(RequestMethod.GET)) {
                continue;
            }
            for (String pattern : e.getKey().getPatternValues()) {
                // GET を明示した Mapping を、メソッド指定なしの Mapping より優先する
                if (!methods.isEmpty() || !result.containsKey(pattern)) {
                    result.put(pattern, e.getValue());
                }
            }
        }
        return result;
    }

    private String fill(String template, HandlerMethod handler) {
        Map<String, MethodParameter> pathParams = new HashMap<>();
        List<MethodParameter> requiredQueries = new ArrayList<>();
        if (handler != null) {
            for (MethodParameter mp : handler.getMethodParameters()) {
                mp.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
                PathVariable pv = mp.getParameterAnnotation(PathVariable.class);
                if (pv != null) {
                    String name = !pv.name().isEmpty() ? pv.name() : mp.getParameterName();
                    pathParams.put(name, mp);
                }
                RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
                if (rp != null && rp.required() && ValueConstants.DEFAULT_NONE.equals(rp.defaultValue())
                        && mp.getParameterType() != Optional.class && !Map.class.isAssignableFrom(mp.getParameterType())) {
                    requiredQueries.add(mp);
                }
            }
        }
        String[] segs = template.split("/", -1);
        StringBuilder out = new StringBuilder();
        String prev = "";
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i];
            if (i > 0) {
                out.append('/');
            }
            Matcher m = VAR.matcher(seg);
            if (!m.matches()) {
                out.append(seg);
                prev = seg;
                continue;
            }
            String name = m.group(1).split(":", 2)[0];
            out.append(pathDummy(name, prev, pathParams.get(name)));
            prev = seg;
        }
        StringBuilder query = new StringBuilder();
        for (MethodParameter mp : requiredQueries) {
            RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
            String name = !rp.name().isEmpty() ? rp.name() : mp.getParameterName();
            query.append(query.length() == 0 ? '?' : '&').append(name).append('=')
                    .append(UriUtils.encodeQueryParam(queryDummy(name, ResolvableType.forMethodParameter(mp)),
                            StandardCharsets.UTF_8));
        }
        return out + query.toString();
    }

    private static String pathDummy(String name, String prev, MethodParameter param) {
        String lower = name.toLowerCase();
        String value;
        if ("scopetype".equals(lower) || "scope".equals(lower)) {
            value = "teams";
        } else if ("teams".equals(prev) || lower.startsWith("team")) {
            value = lower.contains("slug") ? fixture.teamSlug() : String.valueOf(fixture.teamId());
        } else if ("organizations".equals(prev) || lower.startsWith("org")) {
            value = lower.contains("slug") ? fixture.orgSlug() : String.valueOf(fixture.orgId());
        } else if ("scopeid".equals(lower)) {
            // {scopeType}/{scope} を teams で埋めるので、対になるスコープ ID はチーム
            value = String.valueOf(fixture.teamId());
        } else if ("userid".equals(lower)) {
            value = String.valueOf(SCOPE_ADMIN_ID);
        } else if (lower.endsWith("id")) {
            value = String.valueOf(NO_SUCH_ID);
        } else {
            value = NO_SUCH_TOKEN;
        }
        if (param == null) {
            return value;
        }
        // 型に合わない値は引数束縛で 400 になり閉鎖判定まで届かないため、型に合わせて差し替える
        Class<?> type = param.getParameterType();
        if (type == UUID.class) {
            return NO_SUCH_UUID;
        }
        if (type.isEnum()) {
            return enumDummy(type, value);
        }
        if (isIntegral(type) && !value.matches("\\d+")) {
            return String.valueOf(NO_SUCH_ID);
        }
        return value;
    }

    /** 必須クエリのダミー値（名前と型から決める。閉鎖判定まで届かせるのが目的で、業務上の正しさは問わない）。 */
    static String queryDummy(String name, ResolvableType type) {
        Class<?> raw = type.resolve(Object.class);
        if (raw.isArray()) {
            return queryDummy(name, type.getComponentType());
        }
        if (Collection.class.isAssignableFrom(raw)) {
            return queryDummy(name, type.asCollection().getGeneric(0));
        }
        String lower = name.toLowerCase().replace("_", ""); // scope_type と scopeType を同じに扱う
        LocalDate today = LocalDate.now();
        if (raw == UUID.class) {
            return NO_SUCH_UUID;
        }
        if (raw.isEnum()) {
            return enumDummy(raw, "TEAM");
        }
        if (raw == LocalDate.class) {
            return today.toString();
        }
        if (raw == java.time.LocalDateTime.class) {
            return today.atStartOfDay().toString();
        }
        if (raw == java.time.OffsetDateTime.class || raw == java.time.ZonedDateTime.class || raw == java.time.Instant.class) {
            return today.atStartOfDay() + "Z";
        }
        if (raw == java.time.YearMonth.class) {
            return java.time.YearMonth.from(today).toString();
        }
        if (raw == java.time.LocalTime.class) {
            return "09:00";
        }
        if (raw == Boolean.class || raw == boolean.class) {
            return "false";
        }
        if (isIntegral(raw)) {
            if (lower.startsWith("org")) {
                return String.valueOf(fixture.orgId());
            }
            if (lower.startsWith("team") || "scopeid".equals(lower)) {
                return String.valueOf(fixture.teamId());
            }
            if ("userid".equals(lower)) {
                return String.valueOf(SCOPE_ADMIN_ID);
            }
            if ("year".equals(lower)) {
                return String.valueOf(today.getYear());
            }
            if ("month".equals(lower)) {
                return String.valueOf(today.getMonthValue());
            }
            return lower.endsWith("id") || lower.endsWith("ids") ? String.valueOf(NO_SUCH_ID) : "1";
        }
        if ("scopetype".equals(lower) || "scopekind".equals(lower) || "scope".equals(lower)) {
            return "TEAM";
        }
        if (STRING_ENUM_HINTS.containsKey(lower)) {
            return STRING_ENUM_HINTS.get(lower);
        }
        if (lower.equals("from") || lower.equals("to") || lower.endsWith("date")) {
            return today.toString();
        }
        return NO_SUCH_TOKEN;
    }

    private static String enumDummy(Class<?> enumType, String preferred) {
        Object[] constants = enumType.getEnumConstants();
        for (Object c : constants) {
            String n = ((Enum<?>) c).name();
            if (n.equalsIgnoreCase(preferred) || n.equalsIgnoreCase("TEAM")) {
                return n;
            }
        }
        return ((Enum<?>) constants[0]).name();
    }

    private static boolean isIntegral(Class<?> type) {
        return type == Long.class || type == long.class || type == Integer.class || type == int.class
                || type == Short.class || type == short.class;
    }

    /** status の区分（巡回結果の件数集計用）。 */
    private static String bucket(int status, String body) {
        if (status >= 500) {
            return "5xx";
        }
        if (status == 403) {
            return body.contains(GATE_CODE) ? BUCKET_GATE : "403(業務)";
        }
        if (status >= 200 && status < 300) {
            return "2xx";
        }
        if (status >= 300 && status < 400) {
            return "3xx";
        }
        return String.valueOf(status);
    }

    private static RequestPostProcessor as(long userId, String role) {
        return user(Long.toString(userId)).roles(role);
    }

    private static String abbreviate(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200) + "…";
    }

    // =====================================================================
    // fixture
    // =====================================================================

    private record Fixture(Long teamId, String teamSlug, Long orgId, String orgSlug) {
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String teamSlug = FIXTURE_SLUG_PREFIX + "team-" + suffix;
        String orgSlug = FIXTURE_SLUG_PREFIX + "org-" + suffix;
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A3-0巡回 対象チーム", teamSlug);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "A3-0巡回 対象組織", orgSlug);
        MembershipTestHelper.insertActiveUser(em, SCOPE_ADMIN_ID);
        MembershipTestHelper.insertActiveUser(em, SYSTEM_ADMIN_ID);
        // 権限あり: 本番と同じく所属（memberships）＋権限ロール（user_roles）の両方を持つ ADMIN
        MembershipTestHelper.insertMembership(em, SCOPE_ADMIN_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, SCOPE_ADMIN_ID, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, SCOPE_ADMIN_ID, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, SCOPE_ADMIN_ID, "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, SYSTEM_ADMIN_ID, "SYSTEM_ADMIN", null, null);
        return new Fixture(teamId, teamSlug, orgId, orgSlug);
    }
}
