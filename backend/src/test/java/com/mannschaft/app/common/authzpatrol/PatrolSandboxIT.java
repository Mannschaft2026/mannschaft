package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.PatrolStateRestoreException;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.WriteGuard;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.method.HandlerMethod;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 巡回の後始末・状態比較・復元・採番の対照試験（戦役 CMP-261216-0851 第2段 AC-3・AC-4・AC-5・AC-6）。Docker の MySQL を使う。
 *
 * <p>試験専用の合成 Controller（UPDATE・論理削除・物理削除・INSERT がそれぞれ成功する。認可なし）と専用テーブルを使い、実コンテキストの巡回と
 * 同じ部品（{@link PatrolEngine}・{@link PatrolSandbox}・{@link PatrolStateGuard}・{@link PatrolIds}）を通す。
 * 合成 Controller は standalone の MockMvc だけに載せ、通常のコンテキストには載せない。</p>
 */
@Tag("authz-patrol")
@DisplayName("巡回の後始末・状態比較・復元・採番の対照（AC-3〜AC-6）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PatrolSandboxIT extends AbstractMySqlIntegrationTest {

    private static final String SUBJECT_HEADER = "X-Patrol-Subject";
    private static final String ITEMS = "azp_synth_item";
    private static final String BLOCKED = "azp_synth_blocked";
    private static final String LOG = "azp_synth_log";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeAll
    static void createTables(@Autowired JdbcTemplate jdbc) {
        dropTables(jdbc);
        jdbc.execute("CREATE TABLE " + ITEMS + " (id BIGINT NOT NULL PRIMARY KEY, team_id BIGINT NOT NULL, name VARCHAR(50) NOT NULL, "
                + "hits INT NOT NULL DEFAULT 0, deleted_at DATETIME NULL, double_hits INT GENERATED ALWAYS AS (hits * 2) VIRTUAL)");
        // 復元の INSERT だけを拒むテーブル（復元不能の対照）
        jdbc.execute("CREATE TABLE " + BLOCKED + " (id BIGINT NOT NULL PRIMARY KEY, team_id BIGINT NOT NULL, note VARCHAR(50) NOT NULL)");
        jdbc.execute("CREATE TRIGGER azp_synth_blocked_ins BEFORE INSERT ON " + BLOCKED
                + " FOR EACH ROW BEGIN IF NEW.note = 'restore' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'blocked'; END IF; END");
        // bin: 文字集合に変換できないバイト列の列（要約がバイト列の値を扱えることの対照。短縮隊）
        jdbc.execute("CREATE TABLE " + LOG + " (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, memo VARCHAR(50) NOT NULL, bin VARBINARY(16) NULL)");
    }

    @AfterAll
    static void dropTables(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP TABLE IF EXISTS " + ITEMS);
        jdbc.execute("DROP TABLE IF EXISTS " + BLOCKED);
        jdbc.execute("DROP TABLE IF EXISTS " + LOG);
    }

    // ---- 合成 Controller（認可なし。書き込みが成功して状態を変える） -----------------------

    @TestComponent // 通常の Spring コンポーネントスキャンに載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class StateController {
        private final JdbcTemplate jdbc;

        StateController(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @PostMapping("/synthetic/state/teams/{teamId}/update")
        Map<String, Object> update(@PathVariable("teamId") long teamId) {
            return Map.of("n", jdbc.update("UPDATE " + ITEMS + " SET name = 'changed', hits = hits + 1 WHERE team_id = ?", teamId));
        }

        @PostMapping("/synthetic/state/teams/{teamId}/soft-delete")
        Map<String, Object> softDelete(@PathVariable("teamId") long teamId) {
            return Map.of("n", jdbc.update("UPDATE " + ITEMS + " SET deleted_at = NOW() WHERE team_id = ?", teamId));
        }

        @PostMapping("/synthetic/state/teams/{teamId}/hard-delete")
        Map<String, Object> hardDelete(@PathVariable("teamId") long teamId) {
            return Map.of("n", jdbc.update("DELETE FROM " + ITEMS + " WHERE team_id = ?", teamId));
        }

        @PostMapping("/synthetic/state/teams/{teamId}/insert")
        Map<String, Object> insert(@PathVariable("teamId") long teamId) {
            Long next = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) + 1 FROM " + ITEMS, Long.class);
            return Map.of("n", jdbc.update("INSERT INTO " + ITEMS + " (id, team_id, name) VALUES (?, ?, 'inserted')", next, teamId));
        }

        /** ADMIN だけが書ける（正常対照）。 */
        @PostMapping("/synthetic/state/teams/{teamId}/admin-update")
        org.springframework.http.ResponseEntity<Object> adminUpdate(@PathVariable("teamId") long teamId,
                                                                    @RequestHeader(SUBJECT_HEADER) String subject) {
            if (!subject.equals("ADMIN")) {
                return org.springframework.http.ResponseEntity.status(403).body(Map.of("error", Map.of("code", "AUTH_403", "message", "m")));
            }
            jdbc.update("UPDATE " + ITEMS + " SET name = 'by-admin' WHERE team_id = ?", teamId);
            return org.springframework.http.ResponseEntity.ok(Map.of("n", 1));
        }

        /** 復元の INSERT が拒まれる表の行を物理削除する。 */
        @PostMapping("/synthetic/state/teams/{teamId}/blocked-delete")
        Map<String, Object> blockedDelete(@PathVariable("teamId") long teamId) {
            return Map.of("n", jdbc.update("DELETE FROM " + BLOCKED + " WHERE team_id = ?", teamId));
        }

        @GetMapping("/synthetic/state/teams/{teamId}/read")
        Map<String, Object> read(@PathVariable("teamId") long teamId) {
            return Map.of("n", 1);
        }
    }

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new StateController(jdbc)).build();
    }

    private static String handlerOf(String method) {
        return StateController.class.getName() + "#" + method;
    }

    private static PatrolRow row(String httpMethod, String op, String handlerMethod, String classification) {
        return new PatrolRow(httpMethod, "/synthetic/state/teams/{teamId}/" + op, handlerOf(handlerMethod), classification, "PATH",
                "TEST", "合成 Controller");
    }

    private static final PatrolRow UPDATE = row("POST", "update", "update", "SCOPE_MEMBER");
    private static final PatrolRow SOFT_DELETE = row("POST", "soft-delete", "softDelete", "SCOPE_MEMBER");
    private static final PatrolRow HARD_DELETE = row("POST", "hard-delete", "hardDelete", "SCOPE_MEMBER");
    private static final PatrolRow INSERT = row("POST", "insert", "insert", "SCOPE_MEMBER");

    // ---- 環境（巡回が作った行 + 既存の行） ------------------------------------------------

    /** 巡回が作った行（sandbox に記録）と、巡回が作っていない既存行（foreign）。 */
    private record Env(PatrolSandbox sandbox, long teamA, long teamC, long user, long foreignTeam, long foreignUser) {
    }

    private PatrolSandbox newSandbox() {
        PatrolSandbox sb = new PatrolSandbox(jdbc);
        sb.registerOwned(ITEMS, "team_id IN ({teams})");
        sb.registerOwned(BLOCKED, "team_id IN ({teams})");
        sb.registerEphemeral(LOG, "id", null);
        return sb;
    }

    /** 既存行（巡回が作っていない。記録しない）を置く。試験の最後に消す。 */
    private long[] seedForeign() {
        long maxTenant = ((Number) jdbc.queryForObject("SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), "
                + "(SELECT COALESCE(MAX(id), 0) FROM organizations))", Number.class)).longValue();
        long maxUser = ((Number) jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM users", Number.class)).longValue();
        PatrolIds foreign = new PatrolIds();
        long team = foreign.allocate("tenants", maxTenant, 0, 10);
        long user = foreign.allocate("users", maxUser, 0, 10);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            PatrolFixtures.insertTeam(em, team, "既存チーム", "azp-foreign-" + team);
            MembershipTestHelper.insertActiveUser(em, user);
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team, RoleKind.MEMBER);
        });
        jdbc.update("INSERT INTO " + ITEMS + " (id, team_id, name, hits) VALUES (?, ?, 'foreign', 7)", 9_000_000L + team, team);
        jdbc.update("INSERT INTO " + BLOCKED + " (id, team_id, note) VALUES (?, ?, 'foreign')", 9_000_000L + team, team);
        return new long[]{team, user};
    }

    private void removeForeign(long team, long user) {
        jdbc.update("DELETE FROM " + ITEMS + " WHERE team_id = ?", team);
        jdbc.update("DELETE FROM " + BLOCKED + " WHERE team_id = ?", team);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", user);
        jdbc.update("DELETE FROM users WHERE id = ?", user);
        jdbc.update("DELETE FROM teams WHERE id = ?", team);
    }

    /** 巡回の準備: チーム A・C と利用者 1 人を作り、記録し、専用テーブルに行を置く（作るたびに記録してから入れる）。 */
    private Env prepare(PatrolSandbox sb, long foreignTeam, long foreignUser, Runnable midway) {
        long maxTenant = ((Number) jdbc.queryForObject("SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), "
                + "(SELECT COALESCE(MAX(id), 0) FROM organizations))", Number.class)).longValue();
        long maxUser = ((Number) jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM users", Number.class)).longValue();
        long b = PatrolIds.JVM.allocate("tenants", maxTenant, 0, 10);
        long u = PatrolIds.JVM.allocate("users", maxUser, 926_300_000L, 10);
        sb.recordTeam(b);
        sb.recordTeam(b + 1);
        sb.recordUser(u);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            PatrolFixtures.insertTeam(em, b, "巡回 チームA", PatrolIds.JVM.slug("azp9-ta"));
            if (midway != null) {
                midway.run();
            }
            PatrolFixtures.insertTeam(em, b + 1, "巡回 チームC", PatrolIds.JVM.slug("azp9-c"));
            MembershipTestHelper.insertActiveUser(em, u);
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, b, RoleKind.MEMBER);
        });
        jdbc.update("INSERT INTO " + ITEMS + " (id, team_id, name, hits) VALUES (?, ?, 'patrol', 1)", b * 10, b);
        jdbc.update("INSERT INTO " + ITEMS + " (id, team_id, name, hits) VALUES (?, ?, 'patrol2', 2)", b * 10 + 1, b);
        // 'restore' の行の INSERT はトリガーが拒む（復元の INSERT だけが失敗する）。入れてから UPDATE で値を変える
        jdbc.update("INSERT INTO " + BLOCKED + " (id, team_id, note) VALUES (?, ?, 'seed')", b * 10, b);
        jdbc.update("UPDATE " + BLOCKED + " SET note = 'restore' WHERE id = ?", b * 10);
        return new Env(sb, b, b + 1, u, foreignTeam, foreignUser);
    }

    /** 既存行の内容（全列）の写し。後始末・巡回の前後で 1 列も変わらないことを確かめる。 */
    private Map<String, Object> foreignDigest(long team, long user) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("team", jdbc.queryForList("SELECT * FROM teams WHERE id = ?", team));
        d.put("user", jdbc.queryForList("SELECT * FROM users WHERE id = ?", user));
        d.put("membership", jdbc.queryForList("SELECT * FROM memberships WHERE user_id = ? ORDER BY id", user));
        d.put("items", jdbc.queryForList("SELECT * FROM " + ITEMS + " WHERE team_id = ?", team));
        d.put("blocked", jdbc.queryForList("SELECT * FROM " + BLOCKED + " WHERE team_id = ?", team));
        return d;
    }

    /** 巡回が作った資源の全体の写し（要求前後の比較用）。 */
    private static String digest(PatrolStateGuard.Snapshot s) {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(s.tables()).forEach((t, rows) -> new TreeMap<>(rows).forEach((k, r) -> sb.append(t).append('|').append(k).append('|')
                .append(r.hash()).append('\n')));
        return sb.toString();
    }

    // ---- 要求の出し手・URL ---------------------------------------------------------------

    /** 要求の直前に巡回の持ち物の状態を記録しながら、合成 Controller を叩く。 */
    private final class RecordingClient implements Client {
        final List<String> startStates = new ArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        private final PatrolStateGuard stateReader;
        private final MockMvc mvc = mvc();
        /** 0 以外なら、その番号の要求の<b>実行後</b>に例外を投げる（状態を変えたあとの途中例外）。 */
        int failAfterCall;

        RecordingClient(PatrolSandbox sb) {
            this.stateReader = sb.guard();
        }

        @Override
        public Obs call(Subject subject, String method, String url, boolean multipart) {
            startStates.add(digest(stateReader.capture()));
            Obs obs = perform(subject, method, url);
            if (failAfterCall != 0 && calls.incrementAndGet() == failAfterCall) {
                throw new IllegalStateException("注入した例外");
            }
            return obs;
        }

        private Obs perform(Subject subject, String method, String url) {
            try {
                MockHttpServletRequestBuilder rb = MockMvcRequestBuilders.request(HttpMethod.valueOf(method), url)
                        .header(SUBJECT_HEADER, subject.name());
                if (!method.equals("GET")) {
                    rb.contentType(MediaType.APPLICATION_JSON).content("{}");
                }
                MvcResult r = mvc.perform(rb).andReturn();
                String handler = r.getHandler() instanceof HandlerMethod hm ? hm.getBeanType().getName() + "#" + hm.getMethod().getName() : null;
                String body = r.getResponse().getContentAsString();
                String code = body.contains("\"code\":\"") ? body.replaceAll(".*\"code\":\"([^\"]*)\".*", "$1") : null;
                return new Obs(r.getResponse().getStatus(), code, null, handler, false, null);
            } catch (Exception e) {
                return new Obs(500, null, null, null, true, e.getClass().getSimpleName());
            }
        }
    }

    private static UrlFactory urls(Env env) {
        return new UrlFactory() {
            @Override
            public String url(PatrolRow row, UrlSpec spec) {
                long team = switch (spec.tenant()) {
                    case A -> env.teamA();
                    case C -> env.teamC();
                    // 第2段・主体隊で足した別テナント B（子資源の越境の親スコープ）。この試験では使わない
                    case B -> env.foreignTeam();
                    case MISSING -> 999_999_999L;
                };
                return row.path().replace("{teamId}", Long.toString(team));
            }

            @Override
            public boolean multipart(PatrolRow row) {
                return false;
            }

            @Override
            public ScopeShape shape(PatrolRow row) {
                return new ScopeShape(true, false, false);
            }
        };
    }

    // ---- AC-3: 採番 ----------------------------------------------------------------------

    @Test
    @DisplayName("AC-3 対照: 既存の行（巡回が作っていない）より先の ID で作り、後始末のあとに作り直しても先の組の ID・slug と重ならない")
    void ac3_採番は既存行と後始末済みの行に重ならない() {
        long[] foreign = seedForeign();
        PatrolSandbox first = newSandbox();
        PatrolSandbox second = newSandbox();
        try {
            Env a = prepare(first, foreign[0], foreign[1], null);
            assertThat(a.teamA()).as("既存の行より先の ID").isGreaterThan(foreign[0]);
            assertThat(a.user()).isGreaterThan(foreign[1]);
            first.cleanup();
            // 先の組の行は後始末で消えたので、DB の最大 ID は戻る。それでも次の組は同じ ID を再利用しない
            Env b = prepare(second, foreign[0], foreign[1], null);
            assertThat(b.teamA()).as("後始末済みの先の組の ID を再利用しない").isGreaterThan(a.teamC());
            assertThat(b.user()).isGreaterThan(a.user());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id IN (?, ?)", Long.class, foreign[0], b.teamA()))
                    .isEqualTo(2L);
        } finally {
            second.cleanup();
            first.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    // ---- AC-4: 例外を注入しても後始末が走る ---------------------------------------------------

    private void assertNothingLeftAndForeignIntact(Map<String, Long> countsBefore, Map<String, Object> foreignBefore,
                                                   PatrolSandbox sb, long[] foreign) {
        assertThat(sb.residue()).as("巡回が記録した識別子の行が残っていない").isEmpty();
        assertThat(PatrolSandbox.rowCounts(jdbc)).as("全テーブルの行数が巡回の前と同じ（残りも、余計な削除もない）").isEqualTo(countsBefore);
        assertThat(foreignDigest(foreign[0], foreign[1])).as("巡回が作っていない既存行は、消えず内容も変わらない").isEqualTo(foreignBefore);
    }

    @Test
    @DisplayName("AC-4 準備の途中（チーム A だけ作った後）で例外になっても、記録した行は後始末され、既存行は消えず変わらない")
    void ac4_準備途中の例外() {
        long[] foreign = seedForeign();
        try {
            Map<String, Long> counts = PatrolSandbox.rowCounts(jdbc);
            Map<String, Object> foreignBefore = foreignDigest(foreign[0], foreign[1]);
            PatrolSandbox sb = newSandbox();
            assertThatThrownBy(() -> sb.guarded(() -> prepare(sb, foreign[0], foreign[1], () -> {
                throw new IllegalStateException("準備途中の注入");
            }))).hasMessageContaining("準備途中の注入");
            assertNothingLeftAndForeignIntact(counts, foreignBefore, sb, foreign);
        } finally {
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-4 読み取りの途中で例外になっても、後始末が走り、巡回が作った行は残らず、既存行は消えず変わらない")
    void ac4_読み取り途中の例外() {
        long[] foreign = seedForeign();
        try {
            Map<String, Long> counts = PatrolSandbox.rowCounts(jdbc);
            Map<String, Object> foreignBefore = foreignDigest(foreign[0], foreign[1]);
            PatrolSandbox sb = newSandbox();
            assertThatThrownBy(() -> sb.guarded(() -> {
                Env env = prepare(sb, foreign[0], foreign[1], null);
                RecordingClient client = new RecordingClient(sb);
                client.failAfterCall = 2;
                PatrolEngine engine = new PatrolEngine(urls(env), client, sb.guard(), PatrolWritePolicy.denyOnly());
                engine.runReadPhase(List.of(row("GET", "read", "read", "SCOPE_MEMBER")));
                return null;
            })).hasMessageContaining("注入した例外");
            assertNothingLeftAndForeignIntact(counts, foreignBefore, sb, foreign);
        } finally {
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-4・AC-5 書き込みの途中（状態を変えた直後）で例外になると、先に要求前へ復元してから例外を投げ、後始末も走る")
    void ac4_書き込み途中の例外() {
        long[] foreign = seedForeign();
        try {
            Map<String, Long> counts = PatrolSandbox.rowCounts(jdbc);
            Map<String, Object> foreignBefore = foreignDigest(foreign[0], foreign[1]);
            PatrolSandbox sb = newSandbox();
            String[] stateAfterAbort = new String[2];
            assertThatThrownBy(() -> sb.guarded(() -> {
                Env env = prepare(sb, foreign[0], foreign[1], null);
                stateAfterAbort[0] = digest(sb.guard().capture());
                RecordingClient client = new RecordingClient(sb);
                client.failAfterCall = 2;
                PatrolEngine engine = new PatrolEngine(urls(env), client, sb.guard(), PatrolWritePolicy.denyOnly());
                try {
                    engine.runWritePhase(List.of(UPDATE));
                } finally {
                    stateAfterAbort[1] = digest(sb.guard().capture());
                }
                return null;
            })).hasMessageContaining("注入した例外");
            assertThat(stateAfterAbort[1]).as("途中例外のあと、次の要求の前に要求前の状態へ復元されている").isEqualTo(stateAfterAbort[0]);
            assertNothingLeftAndForeignIntact(counts, foreignBefore, sb, foreign);
        } finally {
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-4・AC-6 巡回の最中に勝手に増えた行（登録した一時表。実機では error_reports）は、終了後に残らない")
    void ac4_一時的な行は残らない() {
        long[] foreign = seedForeign();
        try {
            jdbc.update("INSERT INTO " + LOG + " (memo) VALUES ('既存')");
            Map<String, Long> counts = PatrolSandbox.rowCounts(jdbc);
            PatrolSandbox sb = newSandbox();
            prepare(sb, foreign[0], foreign[1], null);
            jdbc.update("INSERT INTO " + LOG + " (memo) VALUES ('巡回由来 1')");
            jdbc.update("INSERT INTO " + LOG + " (memo) VALUES ('巡回由来 2')");
            assertThat(sb.residue()).as("後始末の前は残っている").isNotEmpty();
            sb.cleanup();
            assertThat(sb.residue()).isEmpty();
            assertThat(PatrolSandbox.rowCounts(jdbc)).as("既存の 1 行は残り、巡回由来の 2 行は消えた").isEqualTo(counts);
            assertThat(jdbc.queryForList("SELECT memo FROM " + LOG, String.class)).containsExactly("既存");
        } finally {
            removeForeign(foreign[0], foreign[1]);
            jdbc.update("DELETE FROM " + LOG);
        }
    }

    // ---- AC-5: 状態の検出と復元 ---------------------------------------------------------------

    @Test
    @DisplayName("AC-5 UPDATE・論理削除・物理削除・INSERT がそれぞれ成功する合成 Controller を、拒否が期待される主体が叩くと WRITE_STATE_CHANGED で検出し、後続の主体は同じ初期状態を観測する。既存行は変わらない")
    void ac5_検出と復元() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        try {
            Map<String, Object> foreignBefore = foreignDigest(foreign[0], foreign[1]);
            Env env = prepare(sb, foreign[0], foreign[1], null);
            String initial = digest(sb.guard().capture());
            RecordingClient client = new RecordingClient(sb);
            PatrolEngine engine = new PatrolEngine(urls(env), client, sb.guard(), PatrolWritePolicy.denyOnly());
            engine.runWritePhase(List.of(UPDATE, SOFT_DELETE, HARD_DELETE, INSERT));
            Result r = engine.result();

            // 検出: 4 つの操作 × 拒否が期待される 3 主体（未認証・所属なし・別テナント ADMIN）
            for (PatrolRow op : List.of(UPDATE, SOFT_DELETE, HARD_DELETE, INSERT)) {
                for (Subject s : List.of(Subject.UNAUTH, Subject.OUTSIDER, Subject.CROSS_TENANT_ADMIN)) {
                    PatrolEngine.Violation v = r.violations.get(op.method() + "\t" + op.path() + "\t" + s.name() + "\tWRITE_STATE_CHANGED");
                    assertThat(v).as("%s %s", op.path(), s).isNotNull();
                    assertThat(v.evidence()).as("変化の種類が説明される").contains(ITEMS);
                }
            }
            assertThat(r.violations.get(UPDATE.method() + "\t" + UPDATE.path() + "\tUNAUTH\tWRITE_STATE_CHANGED").evidence()).contains("UPDATE");
            assertThat(r.violations.get(SOFT_DELETE.method() + "\t" + SOFT_DELETE.path() + "\tUNAUTH\tWRITE_STATE_CHANGED").evidence())
                    .contains("論理削除");
            assertThat(r.violations.get(HARD_DELETE.method() + "\t" + HARD_DELETE.path() + "\tUNAUTH\tWRITE_STATE_CHANGED").evidence())
                    .contains("物理削除");
            assertThat(r.violations.get(INSERT.method() + "\t" + INSERT.path() + "\tUNAUTH\tWRITE_STATE_CHANGED").evidence())
                    .contains("INSERT");

            // 復元: どの要求の開始時点も、巡回の最初の状態と同じ（後続の主体が同じ初期状態を観測する）
            assertThat(client.startStates).as("書き込み要求のたびに状態を記録した").hasSizeGreaterThanOrEqualTo(12);
            assertThat(client.startStates).as("すべての要求が同じ初期状態から始まる").containsOnly(initial);
            assertThat(digest(sb.guard().capture())).as("最後も初期状態").isEqualTo(initial);
            assertThat(r.writeRestores).isPositive();

            // 巡回が作っていない既存行は、消えないだけでなく内容も変わらない
            assertThat(foreignDigest(foreign[0], foreign[1])).isEqualTo(foreignBefore);
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-5 対照: 状態の復元をしない（WriteGuard.NONE）と、後続の主体は変わってしまった状態から始まる（復元の試験が検出力を持つ証拠）")
    void ac5_復元しなければ初期状態がずれる() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            String initial = digest(sb.guard().capture());
            RecordingClient client = new RecordingClient(sb);
            PatrolEngine engine = new PatrolEngine(urls(env), client, WriteGuard.NONE, PatrolWritePolicy.denyOnly());
            engine.runWritePhase(List.of(UPDATE));
            assertThat(client.startStates).as("復元しなければ、2 つ目以降の要求は変わった状態から始まる").contains(initial)
                    .anyMatch(state -> !state.equals(initial));
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-5・AC-6 許可リストに登録した正常対照（ADMIN の成功する書き込み）の変更は違反にしないが、次の要求の前に要求前へ復元する。登録のない主体では叩かない")
    void ac5_正常対照は違反にせず復元する() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            String initial = digest(sb.guard().capture());
            PatrolRow adminUpdate = row("POST", "admin-update", "adminUpdate", "ADMIN");
            PatrolWritePolicy policy = PatrolWritePolicy.builder()
                    .withControl("POST", adminUpdate.path(), Subject.ADMIN, "{\"x\":1}").build();
            RecordingClient client = new RecordingClient(sb);
            PatrolEngine engine = new PatrolEngine(urls(env), client, sb.guard(), policy);
            engine.runWritePhase(List.of(adminUpdate));
            Result r = engine.result();
            assertThat(r.writeControlsCalled).isEqualTo(1);
            assertThat(r.writeControlsSucceeded).as("ADMIN の書き込みは期待どおり成功した").isEqualTo(1);
            assertThat(r.violations.keySet()).as("正常対照の変更は違反にしない（拒否側は変えない）").isEmpty();
            assertThat(r.writeRestores).as("成功した変更も要求前へ復元した").isEqualTo(1);
            assertThat(client.startStates).containsOnly(initial);
            assertThat(digest(sb.guard().capture())).isEqualTo(initial);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + ITEMS + " WHERE name = 'by-admin'", Long.class)).isZero();
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-5 復元できなければ当該の組を失敗として中断する（PatrolStateRestoreException。次の主体の要求を出さない）")
    void ac5_復元不能は中断する() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            PatrolRow blocked = row("POST", "blocked-delete", "blockedDelete", "SCOPE_MEMBER");
            RecordingClient client = new RecordingClient(sb);
            PatrolEngine engine = new PatrolEngine(urls(env), client, sb.guard(), PatrolWritePolicy.denyOnly());
            assertThatThrownBy(() -> engine.runWritePhase(List.of(blocked))).isInstanceOf(PatrolStateRestoreException.class)
                    .hasMessageContaining("復元");
            assertThat(client.startStates).as("最初の要求で中断した").hasSize(1);
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("AC-5 拡張点: 資源隊が登録した表・記録した行は、状態比較（INSERT の検出を含む）と後始末の対象になる")
    void ac5_拡張点() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = new PatrolSandbox(jdbc);
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            // 条件で選べない行（主キーで記録する）は、条件の登録が無くても状態比較・後始末の対象
            jdbc.update("INSERT INTO " + LOG + " (id, memo) VALUES (?, 'recorded')", 8_000_000L + env.teamA());
            sb.recordRow(LOG, "id", 8_000_000L + env.teamA());
            assertThat(sb.guard().watchedTables()).contains("users", "teams", "organizations", "memberships", LOG);
            String before = digest(sb.guard().capture());
            jdbc.update("UPDATE " + LOG + " SET memo = 'tampered' WHERE id = ?", 8_000_000L + env.teamA());
            assertThat(digest(sb.guard().capture())).as("記録した行の UPDATE を検出できる").isNotEqualTo(before);
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
            assertThat(sb.residue()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + LOG, Long.class)).as("記録した行は後始末された").isZero();
        }
    }

    @Test
    @DisplayName("AC-5 短縮: 1 往復の要約は、監視対象の値だけの UPDATE・論理削除・物理削除・INSERT・NULL と文字列 'NULL' の入れ替え・"
            + "既存行でない監視外の変化を区別し（監視外は変えない）、変化が無ければ同じ。要約が変われば要求前の全行を取り直す")
    void ac5_要約の検出力() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            jdbc.update("INSERT INTO " + LOG + " (id, memo) VALUES (?, 'NULL')", 8_100_000L + env.teamA());
            sb.recordRow(LOG, "id", 8_100_000L + env.teamA());
            PatrolStateGuard g = sb.guard();
            Map<String, String> base = g.digest();
            assertThat(base).as("全監視テーブルの要約が 1 回で取れる").containsKeys("users", "teams", "memberships", ITEMS, BLOCKED, LOG);
            assertThat(g.digest()).as("変化が無ければ同じ").isEqualTo(base);
            long item = env.teamA() * 10;
            // 監視外（既存行）の変化では変わらない
            jdbc.update("UPDATE " + ITEMS + " SET hits = hits + 1 WHERE id = ?", 9_000_000L + foreign[0]);
            assertThat(g.digest()).as("既存行（監視外）の変化").isEqualTo(base);
            // 監視対象の各種の変化で変わり、戻せば元に戻る
            List<String[]> changes = List.of(
                    new String[]{"UPDATE " + ITEMS + " SET hits = 99 WHERE id = " + item, "UPDATE " + ITEMS + " SET hits = 1 WHERE id = " + item},
                    new String[]{"UPDATE " + ITEMS + " SET deleted_at = NOW() WHERE id = " + item,
                            "UPDATE " + ITEMS + " SET deleted_at = NULL WHERE id = " + item},
                    new String[]{"INSERT INTO " + ITEMS + " (id, team_id, name) VALUES (" + (item + 5) + ", " + env.teamA() + ", 'x')",
                            "DELETE FROM " + ITEMS + " WHERE id = " + (item + 5)},
                    new String[]{"DELETE FROM " + ITEMS + " WHERE id = " + (item + 1),
                            "INSERT INTO " + ITEMS + " (id, team_id, name, hits) VALUES (" + (item + 1) + ", " + env.teamA() + ", 'patrol2', 2)"},
                    // 行の入れ替え（2 行の値を交換）でも変わる
                    new String[]{"UPDATE " + ITEMS + " SET name = IF(id = " + item + ", 'patrol2', 'patrol'), hits = IF(id = " + item + ", 2, 1) "
                            + "WHERE id IN (" + item + ", " + (item + 1) + ")",
                            "UPDATE " + ITEMS + " SET name = IF(id = " + item + ", 'patrol', 'patrol2'), hits = IF(id = " + item + ", 1, 2) "
                                    + "WHERE id IN (" + item + ", " + (item + 1) + ")"});
            for (String[] c : changes) {
                jdbc.execute(c[0]);
                assertThat(g.digest()).as("変化: %s", c[0]).isNotEqualTo(base);
                jdbc.execute(c[1]);
                assertThat(g.digest()).as("戻した: %s", c[1]).isEqualTo(base);
            }
            jdbc.update("UPDATE " + LOG + " SET memo = 'x' WHERE id = ?", 8_100_000L + env.teamA());
            Map<String, String> other = g.digest();
            assertThat(other).as("記録した行の値の変化").isNotEqualTo(base);
            // 文字集合に変換できないバイト列の値も扱え、1 バイトの違いで変わる。NULL と空のバイト列も区別する
            jdbc.update("UPDATE " + LOG + " SET bin = UNHEX('01A2882CC486') WHERE id = ?", 8_100_000L + env.teamA());
            Map<String, String> bin1 = g.digest();
            assertThat(bin1).isNotEqualTo(other);
            jdbc.update("UPDATE " + LOG + " SET bin = UNHEX('01A2882CC487') WHERE id = ?", 8_100_000L + env.teamA());
            assertThat(g.digest()).as("バイト列の 1 バイトの違い").isNotEqualTo(bin1);
            jdbc.update("UPDATE " + LOG + " SET bin = UNHEX('') WHERE id = ?", 8_100_000L + env.teamA());
            assertThat(g.digest()).as("空のバイト列と NULL").isNotEqualTo(other);
            jdbc.update("UPDATE " + LOG + " SET bin = NULL WHERE id = ?", 8_100_000L + env.teamA());
            assertThat(g.digest()).isEqualTo(other);
            // 要求前の状態: 要約が同じなら前回の全行を使い、変わっていれば取り直す（古い全行で復元しない）
            PatrolStateGuard.Token t1 = PatrolStateGuard.unwrap(g.begin());
            assertThat(PatrolStateGuard.unwrap(g.begin())).as("変化が無ければ前回の全行を使う").isSameAs(t1);
            jdbc.update("UPDATE " + LOG + " SET memo = 'NULL' WHERE id = ?", 8_100_000L + env.teamA());
            PatrolStateGuard.Token t2 = PatrolStateGuard.unwrap(g.begin());
            assertThat(t2).isNotSameAs(t1);
            assertThat(digest(t2.full())).isEqualTo(digest(g.capture())).isNotEqualTo(digest(t1.full()));
            Object b2 = g.begin();
            assertThat(g.end(b2)).as("要求前後で変化なし").isNull();
            // 要求の間に監視対象の行が変われば（行操作の累計が増える）、要約で確かめて検出し、要求前へ戻す
            Object b3 = g.begin();
            jdbc.update("UPDATE " + LOG + " SET memo = 'changed-in-request' WHERE id = ?", 8_100_000L + env.teamA());
            assertThat(g.end(b3)).as("要求中の変化を検出する").contains(LOG).contains("UPDATE");
            assertThat(jdbc.queryForObject("SELECT memo FROM " + LOG + " WHERE id = ?", String.class, 8_100_000L + env.teamA()))
                    .as("要求前へ戻した").isEqualTo("NULL");
            // 監視外の行だけが変わった（累計は増えた）ときは、要約が同じなので変化なし
            Object b4 = g.begin();
            jdbc.update("UPDATE " + ITEMS + " SET hits = hits + 1 WHERE id = ?", 9_000_000L + foreign[0]);
            assertThat(g.end(b4)).as("監視外の変化だけ").isNull();
        } finally {
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("監査ログの扱い: 巡回由来の行（巡回の利用者か記録者なし）の増加は数えず、開始時点からある行の UPDATE・削除と、"
            + "巡回の利用者以外を記録者とする行の増加は検出する")
    void 監査ログは巡回由来の増加だけを数えない() {
        long[] foreign = seedForeign();
        PatrolSandbox sb = newSandbox();
        List<Long> ids = new ArrayList<>();
        java.util.function.Function<Long, Long> insertAudit = user -> {
            jdbc.update("INSERT INTO audit_logs (user_id, event_type, created_at) VALUES (?, 'AZP_SYNTH', NOW())", user);
            long id = jdbc.queryForObject("SELECT MAX(id) FROM audit_logs", Long.class);
            ids.add(id);
            return id;
        };
        try {
            Env env = prepare(sb, foreign[0], foreign[1], null);
            long existing = insertAudit.apply(foreign[1]);
            PatrolAuditLogCheck check = PatrolAuditLogCheck.start(jdbc);
            insertAudit.apply(env.user());
            insertAudit.apply(null);
            assertThat(check.problems(jdbc, sb.scope())).as("巡回由来の行の増加は数えない").isEmpty();

            jdbc.update("UPDATE audit_logs SET event_type = 'AZP_TAMPERED' WHERE id = ?", existing);
            assertThat(check.problems(jdbc, sb.scope())).as("開始時点からある行の UPDATE").singleElement().asString().contains("開始時点");
            jdbc.update("UPDATE audit_logs SET event_type = 'AZP_SYNTH' WHERE id = ?", existing);
            assertThat(check.problems(jdbc, sb.scope())).isEmpty();

            jdbc.update("DELETE FROM audit_logs WHERE id = ?", existing);
            assertThat(check.problems(jdbc, sb.scope())).as("開始時点からある行の削除").singleElement().asString().contains("開始時点");

            PatrolAuditLogCheck again = PatrolAuditLogCheck.start(jdbc);
            insertAudit.apply(foreign[1]);
            assertThat(again.problems(jdbc, sb.scope())).as("巡回の利用者以外を記録者とする行の増加").singleElement().asString()
                    .contains("巡回の利用者以外");
        } finally {
            ids.forEach(id -> jdbc.update("DELETE FROM audit_logs WHERE id = ?", id));
            sb.cleanup();
            removeForeign(foreign[0], foreign[1]);
        }
    }

    @Test
    @DisplayName("PatrolWritePolicy: 合成の許可リストの件数と行の対応")
    void 許可リストの登録() {
        PatrolWritePolicy p = PatrolWritePolicy.builder().withControl("POST", "/a", Subject.ADMIN, null)
                .withContract("POST", "/a", Subject.MEMBER, "{}", 409).build();
        assertThat(p.size()).isEqualTo(2);
        assertThat(p.contractsOf(new PatrolRow("POST", "/a", "x.Y#z", "ADMIN", "PATH", "T", "r"))).hasSize(2);
        assertThat(p.contractsOf(new PatrolRow("POST", "/b", "x.Y#z", "ADMIN", "PATH", "T", "r"))).isEmpty();
    }
}
