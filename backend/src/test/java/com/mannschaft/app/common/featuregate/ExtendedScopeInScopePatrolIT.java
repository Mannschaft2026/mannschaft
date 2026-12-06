package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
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
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Statement;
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
 * Controller を機械抽出したもの。生成は {@code extract_screen_api_deps.py --tsv}）を、権限ありのユーザー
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
 * <h2>何を叩くか（パス変数の埋め方）</h2>
 * <p>{@code teams/{x}} の変数はこの試験のチーム（slug を名乗る変数は slug、それ以外は ID）、{@code organizations/{x}} は組織、
 * {@code {scopeType}}・{@code {scope}} は {@code teams}、{@code {scopeId}} はチーム ID、{@code {userId}} 系は自分、
 * それ以外の ID は存在しない値（{@value #NO_SUCH_ID}）、文字列の変数は {@value #NO_SUCH_TOKEN}。存在しない対象の 404・
 * 必須クエリ欠落の 400・業務上の 403 は合格（巡回の観点は 5xx と閉鎖の 403 だけ）。</p>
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
    @PersistenceContext
    private EntityManager em;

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

        Map<String, String> actual = new LinkedHashMap<>(); // key -> 観測（status と本文の先頭）
        for (Row row : rows) {
            String url = fill(row.path());
            RequestPostProcessor who = isSystemAdminPath(row.path()) ? as(SYSTEM_ADMIN_ID, "SYSTEM_ADMIN")
                    : as(SCOPE_ADMIN_ID, "USER");
            String outcome;
            String evidence;
            try {
                MvcResult result = mockMvc.perform(get(url).with(who)).andReturn();
                int status = result.getResponse().getStatus();
                String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
                evidence = status + " " + abbreviate(body);
                if (status >= 500) {
                    outcome = "5xx";
                } else if (body.contains(GATE_CODE)) {
                    outcome = GATE_CODE;
                } else {
                    continue;
                }
            } catch (Exception e) {
                // MockMvc が例外を投げた＝ハンドラ外まで漏れた未処理例外。本番では 500 になる
                outcome = "5xx";
                evidence = "例外 " + e.getClass().getSimpleName() + ": " + abbreviate(String.valueOf(e.getMessage()));
            }
            actual.put(LedgerEntry.key(row.method(), row.path(), outcome), url + " → " + evidence);
        }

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

    private static String fill(String template) {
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
            String lower = name.toLowerCase();
            String value;
            if ("scopetype".equals(lower) || "scope".equals(lower)) {
                value = "teams";
            } else if ("teams".equals(prev) || lower.startsWith("team")) {
                value = lower.contains("slug") || "slug".equals(lower) ? fixture.teamSlug() : String.valueOf(fixture.teamId());
            } else if ("organizations".equals(prev) || lower.startsWith("org")) {
                value = lower.contains("slug") || "slug".equals(lower) ? fixture.orgSlug() : String.valueOf(fixture.orgId());
            } else if ("scopeid".equals(lower)) {
                // {scopeType}/{scope} を teams で埋めるので、対になるスコープ ID はチーム
                value = String.valueOf(fixture.teamId());
            } else if ("userid".equals(lower)) {
                value = String.valueOf(SCOPE_ADMIN_ID);
            } else if (lower.endsWith("id") || "id".equals(lower)) {
                value = String.valueOf(NO_SUCH_ID);
            } else {
                value = NO_SUCH_TOKEN;
            }
            out.append(value);
            prev = seg;
        }
        return out.toString();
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
