package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Kind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.method.HandlerMethod;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可巡回の判定ロジックの検出力の対照（受け入れ条件 AC-9、戦役 CMP-261216-0851）。
 *
 * <p>テスト専用の合成 Controller を置き、巡回の判定エンジン（{@link PatrolEngine}。実コンテキストの巡回と同じもの）が
 * 欠陥を違反として検出し、健全な Controller は検出しないことを確かめる。「巡回が全部緑」が「検出力がない」ことの証拠にならないための試験で、
 * 製品の Controller には手を入れない。</p>
 * <ul>
 *   <li>① 認可なしでデータを返す: 未認証・所属なし・別テナント ADMIN が 2xx になる（AC-5・AC-4）。</li>
 *   <li>② 越境に 403・不在に 404 と割れる: 存在の有無が応答で分かる（AC-6）。</li>
 *   <li>③ 下位ロールだけ通る: ADMIN が拒否され MEMBER が通る（ADMIN 行の MEMBER が 2xx。正常対照も成立しない）。</li>
 *   <li>④ 健全: 違反なし・正常対照が成立。</li>
 * </ul>
 */
@Tag("authz-patrol")
@DisplayName("認可巡回の検出力の対照（合成 Controller。AC-9）")
class PatrolEngineDetectionTest {

    private static final String SUBJECT_HEADER = "X-Patrol-Subject";
    private static final String REAL_TEAM = "1";
    private static final String MISSING_TEAM = "999";

    // ---- 合成 Controller -------------------------------------------------

    /** ① 認可なしでデータを返す。 */
    @TestComponent // 通常の Spring コンポーネントスキャン（@SpringBootTest）に載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class LeakyController {
        @GetMapping("/synthetic/leaky/teams/{teamId}/data")
        Map<String, Object> read(@PathVariable("teamId") String teamId) {
            return Map.of("secret", 1);
        }

        @PostMapping("/synthetic/leaky/teams/{teamId}/data")
        Map<String, Object> write(@PathVariable("teamId") String teamId) {
            return Map.of("created", 1);
        }
    }

    /** ② 越境に 403・不在に 404 と割れる（存在秘匿の破れ）。ほかは健全。 */
    @TestComponent // 通常の Spring コンポーネントスキャン（@SpringBootTest）に載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class SplitController {
        @GetMapping("/synthetic/split/teams/{teamId}/data")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (subject.equals("ADMIN") || subject.equals("MEMBER")) {
                return REAL_TEAM.equals(teamId) ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
            }
            return REAL_TEAM.equals(teamId) ? error(403, "AUTH_403") : error(404, "RES_404");
        }
    }

    /** ③ 下位ロールだけ通る（MEMBER が通り、ADMIN は拒否される）。 */
    @TestComponent // 通常の Spring コンポーネントスキャン（@SpringBootTest）に載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class InvertedController {
        @GetMapping("/synthetic/inverted/teams/{teamId}/admin-data")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            return subject.equals("MEMBER") ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
        }
    }

    /** ④ 健全。メンバー向けと管理向けを持ち、越境と不在は同じ応答にする。 */
    @TestComponent // 通常の Spring コンポーネントスキャン（@SpringBootTest）に載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class HealthyController {
        @GetMapping("/synthetic/healthy/teams/{teamId}/data")
        ResponseEntity<Object> member(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            boolean inside = subject.equals("ADMIN") || subject.equals("MEMBER");
            return inside && REAL_TEAM.equals(teamId) ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
        }

        @GetMapping("/synthetic/healthy/teams/{teamId}/admin-data")
        ResponseEntity<Object> admin(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (subject.equals("MEMBER") && REAL_TEAM.equals(teamId)) {
                return error(403, "AUTH_403");
            }
            return subject.equals("ADMIN") && REAL_TEAM.equals(teamId) ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
        }
    }

    /** 5xx（未処理例外）になる。 */
    @TestComponent // 通常の Spring コンポーネントスキャン（@SpringBootTest）に載せない。standaloneSetup でだけ使う
    @Controller
    @ResponseBody
    static class BrokenController {
        @GetMapping("/synthetic/broken/teams/{teamId}/data")
        Map<String, Object> read(@PathVariable("teamId") String teamId) {
            throw new IllegalStateException("合成の 5xx");
        }
    }

    private static ResponseEntity<Object> error(int status, String code) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", Map.of("code", code, "message", "m-" + code)));
    }

    // ---- 巡回の差し替え部品 ------------------------------------------------

    private static final MockMvc MVC = MockMvcBuilders.standaloneSetup(new LeakyController(), new SplitController(),
            new InvertedController(), new HealthyController(), new BrokenController()).build();

    private static final Client CLIENT = (subject, method, url, multipart) -> {
        try {
            MockHttpServletRequestBuilder rb = MockMvcRequestBuilders.request(HttpMethod.valueOf(method), url)
                    .header(SUBJECT_HEADER, subject.name());
            if (!method.equals("GET")) {
                rb.contentType(MediaType.APPLICATION_JSON).content("{}");
            }
            MvcResult r = MVC.perform(rb).andReturn();
            String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
            String code = body.contains("\"code\":\"") ? body.replaceAll(".*\"code\":\"([^\"]*)\".*", "$1") : null;
            String message = body.contains("\"message\":\"") ? body.replaceAll(".*\"message\":\"([^\"]*)\".*", "$1") : null;
            String handler = r.getHandler() instanceof HandlerMethod hm
                    ? hm.getBeanType().getName() + "#" + hm.getMethod().getName() : null;
            return new Obs(r.getResponse().getStatus(), code, message, handler, false, null);
        } catch (Exception e) {
            return new Obs(500, null, null, null, true, e.getClass().getSimpleName());
        }
    };

    private static final UrlFactory URLS = new UrlFactory() {
        @Override
        public String url(PatrolRow row, UrlSpec spec) {
            String team = switch (spec.tenant()) {
                case A -> REAL_TEAM;
                case MISSING -> MISSING_TEAM;
                case C -> "7";
                case B -> "2";
            };
            return row.path().replace("{teamId}", team);
        }

        @Override
        public boolean multipart(PatrolRow row) {
            return false;
        }

        @Override
        public ScopeShape shape(PatrolRow row) {
            return new ScopeShape(row.path().contains("{teamId}"), false, false);
        }
    };

    private static PatrolRow row(String method, String path, String controller, String handlerMethod, String classification) {
        return new PatrolRow(method, path, controller + "#" + handlerMethod, classification, "PATH", "TEST", "合成 Controller");
    }

    private static String cls(Class<?> c) {
        return c.getName();
    }

    private static Result run(List<PatrolRow> rows) {
        PatrolEngine engine = new PatrolEngine(URLS, CLIENT);
        engine.runReadPhase(rows);
        engine.runWritePhase(rows);
        return engine.result();
    }

    private static Set<String> invariantsOf(Result r, String path) {
        Set<String> s = new java.util.TreeSet<>();
        r.violations.values().stream().filter(v -> v.path().equals(path))
                .forEach(v -> s.add(v.subject() + ":" + v.invariant()));
        return s;
    }

    // ---- 試験 -----------------------------------------------------------

    @Test
    @DisplayName("① 認可なしでデータを返す Controller は、未認証・所属なし・別テナント ADMIN の 2xx を違反として検出する（書き込みも拒否が期待される主体で検出する）")
    void 認可なしを検出する() {
        PatrolRow read = row("GET", "/synthetic/leaky/teams/{teamId}/data", cls(LeakyController.class), "read", "SCOPE_MEMBER");
        PatrolRow write = row("POST", "/synthetic/leaky/teams/{teamId}/data", cls(LeakyController.class), "write", "SCOPE_MEMBER");
        Result r = run(List.of(read, write));
        assertThat(invariantsOf(r, read.path())).contains("UNAUTH:UNAUTH_2XX", "OUTSIDER:OUTSIDER_2XX",
                "CROSS_TENANT_ADMIN:CROSS_TENANT_ADMIN_2XX");
        // 書き込みも、拒否が期待される主体でだけ叩かれて検出される（正常系の書き込みはしない: ADMIN・MEMBER の書き込みは 0 件）
        Set<String> writeViolations = invariantsOf(r, write.path());
        assertThat(writeViolations).contains("UNAUTH:UNAUTH_2XX", "OUTSIDER:OUTSIDER_2XX", "CROSS_TENANT_ADMIN:CROSS_TENANT_ADMIN_2XX");
        // 書き込みで叩いた主体は、拒否が期待される 3 つ（未認証・所属なし・別テナント ADMIN）と種別取り違えの 1 つだけ
        assertThat(r.writesCalled).isEqualTo(4);
    }

    @Test
    @DisplayName("② 越境に 403・不在に 404 と割れる Controller は、存在秘匿の破れ（EXISTENCE_HIDING）として検出する。2xx の違反は出さない")
    void 存在秘匿の破れを検出する() {
        PatrolRow split = row("GET", "/synthetic/split/teams/{teamId}/data", cls(SplitController.class), "read", "SCOPE_MEMBER");
        Result r = run(List.of(split));
        assertThat(invariantsOf(r, split.path())).containsExactly("CROSS_TENANT_ADMIN:EXISTENCE_HIDING");
        assertThat(r.existenceTargets).isEqualTo(1);
        assertThat(r.existenceMatched).isZero();
    }

    @Test
    @DisplayName("③ 下位ロールだけ通る Controller は、ADMIN 行の MEMBER 2xx を違反として検出し、ADMIN の正常対照が成立しない（入力生成不能。合格に数えない）")
    void 下位ロールだけ通るを検出する() {
        PatrolRow inverted = row("GET", "/synthetic/inverted/teams/{teamId}/admin-data", cls(InvertedController.class), "read", "ADMIN");
        Result r = run(List.of(inverted));
        assertThat(invariantsOf(r, inverted.path())).contains("MEMBER:MEMBER_ON_ADMIN_2XX");
        assertThat(r.reach.get("ADMIN")).as("[対象, 成立]").containsExactly(1, 0);
        assertThat(r.uncontrolled).hasSize(1);
        assertThat(r.uncontrolled.get(0).kind()).isEqualTo(Kind.DENIED);
    }

    @Test
    @DisplayName("④ 健全な Controller（メンバー向け・管理向け）は、違反を出さず、正常対照が成立する")
    void 健全は検出しない() {
        PatrolRow member = row("GET", "/synthetic/healthy/teams/{teamId}/data", cls(HealthyController.class), "member", "SCOPE_MEMBER");
        PatrolRow admin = row("GET", "/synthetic/healthy/teams/{teamId}/admin-data", cls(HealthyController.class), "admin", "ADMIN");
        Result r = run(List.of(member, admin));
        assertThat(r.violations).isEmpty();
        assertThat(r.reach.get("SCOPE_MEMBER")).containsExactly(1, 1);
        assertThat(r.reach.get("ADMIN")).containsExactly(1, 1);
        assertThat(r.uncontrolled).isEmpty();
        assertThat(r.existenceTargets).isEqualTo(2);
        assertThat(r.existenceMatched).isEqualTo(2);
    }

    @Test
    @DisplayName("5xx（未処理例外）は SERVER_5XX として検出する")
    void 五xxを検出する() {
        PatrolRow broken = row("GET", "/synthetic/broken/teams/{teamId}/data", cls(BrokenController.class), "read", "SCOPE_MEMBER");
        Result r = run(List.of(broken));
        assertThat(invariantsOf(r, broken.path())).contains("UNAUTH:SERVER_5XX", "ADMIN:SERVER_5XX");
        assertThat(r.total(Kind.SERVER_ERROR)).isPositive();
    }

    @Test
    @DisplayName("AC-8 応答の分類: 入力不正（400 等）とハンドラ未解決は認可拒否に数えず、404 は期待した Controller が処理したものだけ秘匿の拒否に数える")
    void 応答の分類() {
        PatrolRow row = row("GET", "/x", "a.b.C", "m", "SCOPE_MEMBER");
        String handler = "a.b.C#m";
        assertThat(PatrolEngine.kindOf(row, new Obs(200, null, null, handler, false, null))).isEqualTo(Kind.SUCCESS);
        assertThat(PatrolEngine.kindOf(row, new Obs(401, null, null, null, false, null))).isEqualTo(Kind.DENIED);
        assertThat(PatrolEngine.kindOf(row, new Obs(403, "AUTH_403", "m", handler, false, null))).isEqualTo(Kind.DENIED);
        assertThat(PatrolEngine.kindOf(row, new Obs(404, "RES_404", "m", handler, false, null))).isEqualTo(Kind.DENIED);
        assertThat(PatrolEngine.kindOf(row, new Obs(404, null, null, null, false, null))).as("ハンドラ未解決の 404").isEqualTo(Kind.UNRESOLVED);
        assertThat(PatrolEngine.kindOf(row, new Obs(404, "RES_404", "m", "x.y.Other#m", false, null))).as("別の Controller が処理した").isEqualTo(Kind.UNRESOLVED);
        assertThat(PatrolEngine.kindOf(row, new Obs(400, "VAL_001", "m", handler, false, null))).isEqualTo(Kind.INVALID_INPUT);
        assertThat(PatrolEngine.kindOf(row, new Obs(422, null, null, handler, false, null))).isEqualTo(Kind.INVALID_INPUT);
        assertThat(PatrolEngine.kindOf(row, new Obs(500, null, null, handler, false, null))).isEqualTo(Kind.SERVER_ERROR);
        assertThat(PatrolEngine.kindOf(row, new Obs(500, null, null, null, true, "IllegalStateException"))).isEqualTo(Kind.SERVER_ERROR);
        assertThat(PatrolEngine.kindOf(row, new Obs(403, "FEATURE_GATE_001", "m", null, false, null)))
                .as("機能ゲートの拒否は認可に届いていない").isEqualTo(Kind.GATE_BLOCKED);
        // 「認可拒否に数えない」ものは違反判定の 2xx でもない（SUCCESS だけが 2xx の違反になる）
        assertThat(Set.of(Kind.INVALID_INPUT, Kind.UNRESOLVED, Kind.GATE_BLOCKED)).doesNotContain(Kind.DENIED, Kind.SUCCESS);
    }

    @Test
    @DisplayName("主体の割り当て: PUBLIC は拒否主体なし、運営専用は運営以外すべて、ADMIN 行だけ MEMBER・SUPPORTER・GUEST を含む")
    void 拒否主体の割り当て() {
        assertThat(PatrolEngine.deniedSubjects(row("GET", "/p", "a.B", "m", "PUBLIC"))).isEmpty();
        assertThat(PatrolEngine.deniedSubjects(row("GET", "/s", "a.B", "m", "SELF")).keySet()).containsExactly(Subject.UNAUTH);
        assertThat(PatrolEngine.deniedSubjects(row("GET", "/m", "a.B", "m", "SCOPE_MEMBER")).keySet())
                .containsExactly(Subject.UNAUTH, Subject.OUTSIDER, Subject.CROSS_TENANT_ADMIN);
        assertThat(PatrolEngine.deniedSubjects(row("GET", "/a", "a.B", "m", "ADMIN")).keySet())
                .containsExactly(Subject.UNAUTH, Subject.OUTSIDER, Subject.CROSS_TENANT_ADMIN, Subject.MEMBER,
                        Subject.SUPPORTER, Subject.GUEST);
        PatrolRow sys = new PatrolRow("GET", "/sys", "a.B#m", "ADMIN", "NONE", "MARKER", "SYSTEM_ADMIN: hasRole");
        assertThat(PatrolEngine.deniedSubjects(sys).keySet())
                .containsExactly(Subject.UNAUTH, Subject.OUTSIDER, Subject.MEMBER, Subject.ADMIN, Subject.CROSS_TENANT_ADMIN);
        assertThat(PatrolEngine.deniedSubjects(new PatrolRow("POST", "/g", "a.B#m", "UNDETERMINED", "NONE", "CODE_READ", "x")).keySet())
                .containsExactly(Subject.UNAUTH);
    }
}
