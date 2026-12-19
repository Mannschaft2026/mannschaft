package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolChildContracts.Child;
import com.mannschaft.app.common.authzpatrol.PatrolChildContracts.Required;
import com.mannschaft.app.common.authzpatrol.PatrolDelegations.AltPath;
import com.mannschaft.app.common.authzpatrol.PatrolDelegations.Delegation;
import com.mannschaft.app.common.authzpatrol.PatrolDelegations.PlainDeputy;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Kind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.method.HandlerMethod;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主体隊の不変条件の検出力の対照（戦役 CMP-261216-0851 第2段、AC-19）。
 *
 * <p>新しい違反型ごとに、欠陥のある合成 Controller を「混ぜると赤（違反を検出）」、健全な合成 Controller に「外すと緑（違反なし）」を
 * 確かめる。作法は {@link PatrolEngineDetectionTest} と同じ（standalone の MockMvc にだけ載せ、通常のコンテキストには載せない。
 * 主体は要求ヘッダで合成 Controller に伝える）。</p>
 * <ul>
 *   <li>{@code SUPPORTER_ON_ADMIN_2XX}・{@code GUEST_ON_ADMIN_2XX}（AC-15）</li>
 *   <li>{@code DEPUTY_WITHOUT_PERMISSION_2XX}（AC-16。①が不成立の書き込み行では③の拒否を数えない）</li>
 *   <li>{@code CHILD_EXISTENCE_HIDING}（AC-12。既存の {@code EXISTENCE_HIDING} と別名で、両方が残る）</li>
 *   <li>{@code CHILD_CROSS_TENANT}（AC-13）</li>
 *   <li>{@code CONTRACT_DENY_2XX}・{@code CONTRACT_ALLOW_DENIED}（AC-17 の個別契約）</li>
 *   <li>観測（AC-18。SCOPE_MEMBER の GET で SUPPORTER・GUEST の 2xx は違反にしない）</li>
 * </ul>
 */
@Tag("authz-patrol")
@DisplayName("主体隊の不変条件の検出力の対照（合成 Controller。AC-19）")
class PatrolPrincipalDetectionTest {

    private static final String SUBJECT_HEADER = "X-Patrol-Subject";
    private static final String TEAM_A = "1";
    private static final String TEAM_B = "2";
    private static final String TEAM_C = "7";
    private static final String TEAM_MISSING = "999";
    private static final String ITEM_A = "10";
    private static final String ITEM_B = "20";
    private static final String ITEM_MISSING = "9999";

    // ---- 合成 Controller -------------------------------------------------

    /** 対象スコープ A の内側の主体（在籍・ロールを持つ）。 */
    private static boolean insideA(String subject) {
        return Set.of("ADMIN", "MEMBER", "SUPPORTER", "GUEST", "DEPUTY_ADMIN", "DEPUTY_ADMIN_DELEGATED").contains(subject);
    }

    /** ADMIN 区分: 欠陥版は SUPPORTER・GUEST にも 2xx を返す（読み・書き）。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class LeakyAdminController {
        @GetMapping("/synthetic/leaky-admin/teams/{teamId}/settings")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return leaky(teamId, subject);
        }

        @PostMapping("/synthetic/leaky-admin/teams/{teamId}/settings")
        ResponseEntity<Object> write(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return leaky(teamId, subject);
        }

        private ResponseEntity<Object> leaky(String teamId, String subject) {
            if (!TEAM_A.equals(teamId) || !Set.of("ADMIN", "SUPPORTER", "GUEST").contains(subject)) {
                return error(subject.equals("UNAUTH") ? 401 : 404, "RES_404");
            }
            return ResponseEntity.ok(Map.of("v", 1));
        }
    }

    /** ADMIN 区分の健全版: ADMIN だけが 2xx。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class HealthyAdminController {
        @GetMapping("/synthetic/healthy-admin/teams/{teamId}/settings")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return adminOnly(teamId, subject);
        }

        @PostMapping("/synthetic/healthy-admin/teams/{teamId}/settings")
        ResponseEntity<Object> write(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return adminOnly(teamId, subject);
        }
    }

    /**
     * 入力の検証が認可より先に来る ADMIN 区分の行（Codex 2回目の検分の指摘3）。GET は必須のクエリ {@code q} が無いと、主体に関わらず
     * 引数束縛で 400 になる。POST は本文の {@code name} が無いと 400。どちらも 400 の主体は「2xx でない」だけで、拒否は確かめていない。
     */
    @TestComponent
    @Controller
    @ResponseBody
    static class ValidateFirstController {
        @GetMapping("/synthetic/validate-first/teams/{teamId}/settings")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestParam("q") String q,
                                    @RequestHeader(SUBJECT_HEADER) String subject) {
            return adminOnly(teamId, subject);
        }

        @PostMapping("/synthetic/validate-first/teams/{teamId}/settings")
        ResponseEntity<Object> write(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject,
                                     @RequestBody Map<String, Object> body) {
            if (!body.containsKey("name")) {
                return error(400, "VALIDATION");
            }
            return adminOnly(teamId, subject);
        }
    }

    private static ResponseEntity<Object> adminOnly(String teamId, String subject) {
        if (subject.equals("UNAUTH")) {
            return error(401, "AUTH_001");
        }
        if (!TEAM_A.equals(teamId) || !insideA(subject)) {
            return error(404, "RES_404");
        }
        return subject.equals("ADMIN") ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
    }

    /** DELEGATED 区分。欠陥版は権限なし DEPUTY にも 2xx、健全版は ADMIN と委譲権限つき DEPUTY だけ。本文が要る書き込みも置く。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class DelegatedController {
        @GetMapping("/synthetic/delegated-leaky/teams/{teamId}/data")
        ResponseEntity<Object> leakyRead(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return delegated(teamId, subject, true);
        }

        @PostMapping("/synthetic/delegated-leaky/teams/{teamId}/data")
        ResponseEntity<Object> leakyWrite(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return delegated(teamId, subject, true);
        }

        @GetMapping("/synthetic/delegated-healthy/teams/{teamId}/data")
        ResponseEntity<Object> healthyRead(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return delegated(teamId, subject, false);
        }

        @PostMapping("/synthetic/delegated-healthy/teams/{teamId}/data")
        ResponseEntity<Object> healthyWrite(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return delegated(teamId, subject, false);
        }

        /** 本文の検証が認可より先に来る（空の本文では全主体 400）。①が成立しないので③の 400 を拒否に数えてはならない。 */
        @PostMapping("/synthetic/delegated-body/teams/{teamId}/data")
        ResponseEntity<Object> bodyFirst(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject,
                                         @RequestBody Map<String, Object> body) {
            if (!body.containsKey("title")) {
                return error(400, "VALIDATION");
            }
            return delegated(teamId, subject, false);
        }

        /** 権限なし DEPUTY にロールだけで許可（契約表 §1.2 の型）。 */
        @PostMapping("/synthetic/delegated-role/teams/{teamId}/data")
        ResponseEntity<Object> role(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return delegated(teamId, subject, true);
        }
    }

    private static ResponseEntity<Object> delegated(String teamId, String subject, boolean plainDeputyPasses) {
        if (subject.equals("UNAUTH")) {
            return error(401, "AUTH_001");
        }
        if (!TEAM_A.equals(teamId) || !insideA(subject)) {
            return error(404, "RES_404");
        }
        boolean ok = subject.equals("ADMIN") || subject.equals("DEPUTY_ADMIN_DELEGATED")
                || (plainDeputyPasses && subject.equals("DEPUTY_ADMIN"));
        return ok ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
    }

    /** 子資源（AC-12・AC-13）。欠陥版は「実在すれば 403・不在なら 404」と割れ、パスのスコープと資源のスコープを突き合わせない。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class ChildController {
        @GetMapping("/synthetic/child-split/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> split(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                     @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            // スコープの存在秘匿は守る（不在スコープも実在スコープも、外の主体には同じ 404）
            if (!TEAM_A.equals(teamId) && !TEAM_B.equals(teamId)) {
                return error(404, "RES_404");
            }
            // 子資源を先に引いて、不在なら 404・実在なら（主体の内外で）403 と割れる
            if (!ITEM_A.equals(itemId) && !ITEM_B.equals(itemId)) {
                return error(404, "RES_404");
            }
            boolean owner = (ITEM_A.equals(itemId) && insideA(subject)) || (ITEM_B.equals(itemId) && subject.equals("CROSS_TENANT_ADMIN"));
            return owner ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
        }

        @GetMapping("/synthetic/child-healthy/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> healthy(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                       @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            boolean visible = (TEAM_A.equals(teamId) && ITEM_A.equals(itemId) && insideA(subject))
                    || (TEAM_B.equals(teamId) && ITEM_B.equals(itemId) && subject.equals("CROSS_TENANT_ADMIN"));
            return visible ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
        }

        /** スコープ軸と子資源軸の両方で割れる（EXISTENCE_HIDING と CHILD_EXISTENCE_HIDING の両方が残ること）。 */
        @GetMapping("/synthetic/child-both/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> both(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                    @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!TEAM_A.equals(teamId) && !TEAM_B.equals(teamId)) {
                return error(404, "SCOPE_404");
            }
            if (!insideA(subject)) {
                return ITEM_A.equals(itemId) ? error(403, "AUTH_403") : error(404, "RES_404");
            }
            return ITEM_A.equals(itemId) ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
        }

        /**
         * 子資源だけで判定する（パスのスコープを見ない。アンケート回答者一覧のように surveyId と利用者だけをサービスへ渡す形）。
         * 子資源軸では割れる（実在 403・不在 404）が、親スコープの実在・不在では割れない（指摘2）。
         */
        @GetMapping("/synthetic/child-only/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> childOnly(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                         @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!ITEM_A.equals(itemId) && !ITEM_B.equals(itemId)) {
                return error(404, "RES_404");
            }
            return ITEM_A.equals(itemId) && insideA(subject) ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
        }

        /**
         * 本文の必須項目を認可より先に検証する書き込み（確認通知テンプレートの更新の形。指摘1）。{@code leaky} なら、有効な本文で
         * 子資源の実在 403・不在 404 と割れる。健全版は両方 404。
         */
        @PostMapping("/synthetic/child-body-leaky/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> bodyLeaky(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                         @RequestHeader(SUBJECT_HEADER) String subject, @RequestBody Map<String, Object> body) {
            return bodyFirst(teamId, itemId, subject, body, true);
        }

        @PostMapping("/synthetic/child-body-healthy/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> bodyHealthy(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                           @RequestHeader(SUBJECT_HEADER) String subject, @RequestBody Map<String, Object> body) {
            return bodyFirst(teamId, itemId, subject, body, false);
        }

        private ResponseEntity<Object> bodyFirst(String teamId, String itemId, String subject, Map<String, Object> body, boolean leaky) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!body.containsKey("name")) {
                return error(400, "VALIDATION");
            }
            boolean inside = TEAM_A.equals(teamId) && ITEM_A.equals(itemId) && insideA(subject);
            if (inside) {
                return ResponseEntity.ok(Map.of("v", 1));
            }
            return leaky && ITEM_A.equals(itemId) ? error(403, "AUTH_403") : error(404, "RES_404");
        }
    }

    /** 個別契約（AC-17）。本文つきの書き込みで、欠陥版は SUPPORTER にも 201・健全版は 403。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class ContractController {
        @PostMapping("/synthetic/contract-leaky/teams/{teamId}/posts")
        ResponseEntity<Object> leaky(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject,
                                     @RequestBody Map<String, Object> body) {
            return post(teamId, subject, body, true);
        }

        @PostMapping("/synthetic/contract-healthy/teams/{teamId}/posts")
        ResponseEntity<Object> healthy(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject,
                                       @RequestBody Map<String, Object> body) {
            return post(teamId, subject, body, false);
        }

        /** 許可されるべき SUPPORTER を拒否する（過剰拒否）。 */
        @PostMapping("/synthetic/contract-overdeny/teams/{teamId}/reactions")
        ResponseEntity<Object> overDeny(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            return subject.equals("ADMIN") && TEAM_A.equals(teamId) ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
        }

        private ResponseEntity<Object> post(String teamId, String subject, Map<String, Object> body, boolean supporterPasses) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!body.containsKey("content")) {
                return error(400, "VALIDATION");
            }
            if (!TEAM_A.equals(teamId) || !insideA(subject)) {
                return error(404, "RES_404");
            }
            boolean ok = subject.equals("ADMIN") || subject.equals("MEMBER") || (supporterPasses && subject.equals("SUPPORTER"));
            return ok ? ResponseEntity.status(201).body(Map.of("v", 1)) : error(403, "AUTH_403");
        }
    }

    /** 状態（合成の「DB」）。{@link #STATE_GUARD} が要求の前後で比べ、変わっていれば要求前へ戻す。 */
    private static final java.util.concurrent.atomic.AtomicInteger STATE = new java.util.concurrent.atomic.AtomicInteger();

    /** 合成の状態比較（本物の {@code PatrolStateGuard} の代わり）。 */
    private static final PatrolEngine.WriteGuard STATE_GUARD = new PatrolEngine.WriteGuard() {
        @Override
        public Object begin() {
            return STATE.get();
        }

        @Override
        public String end(Object token) {
            int before = (Integer) token;
            int after = STATE.getAndSet(before);
            return after == before ? null : "state " + before + "→" + after;
        }

        @Override
        public void abort(Object token, Throwable cause) {
            STATE.set((Integer) token);
        }
    };

    /**
     * 拒否を期待する個別契約の状態変更（Codex 3回目の検分の指摘1）。欠陥版は「状態を更新してから」SUPPORTER に 403 を返す。
     * 健全版は認可の後に更新する。どちらも MEMBER（許可が期待される契約）では更新して 201。
     */
    @TestComponent
    @Controller
    @ResponseBody
    static class StateController {
        @PostMapping("/synthetic/state-leaky/teams/{teamId}/posts")
        ResponseEntity<Object> leaky(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return write(teamId, subject, true);
        }

        @PostMapping("/synthetic/state-healthy/teams/{teamId}/posts")
        ResponseEntity<Object> healthy(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            return write(teamId, subject, false);
        }

        private ResponseEntity<Object> write(String teamId, String subject, boolean updateFirst) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!TEAM_A.equals(teamId) || !insideA(subject)) {
                return error(404, "RES_404");
            }
            if (updateFirst) {
                STATE.incrementAndGet();
            }
            boolean ok = subject.equals("ADMIN") || subject.equals("MEMBER");
            if (!ok) {
                return error(403, "AUTH_403");
            }
            if (!updateFirst) {
                STATE.incrementAndGet();
            }
            return ResponseEntity.status(201).body(Map.of("v", 1));
        }
    }

    /** 作成者本人の経路（AC-16 ②。Codex 3回目の検分の指摘2）の資源 ID（権限なし DEPUTY が作成した資源）。 */
    private static final String ITEM_BY_DEPUTY = "30";

    /**
     * DELEGATED 区分の、作成者本人の経路を持つ書き込み。健全版は ADMIN・委譲 DEPUTY と「自分の作成した資源の権限なし DEPUTY」だけ許可。
     * 作成者経路の欠陥版は自分の資源でも権限なし DEPUTY を拒否し、他人資源の欠陥版は他人（管理者）の資源でも権限なし DEPUTY を許可する。
     */
    @TestComponent
    @Controller
    @ResponseBody
    static class AuthorController {
        @PostMapping("/synthetic/author-healthy/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> healthy(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                       @RequestHeader(SUBJECT_HEADER) String subject) {
            return author(teamId, itemId, subject, true, false);
        }

        @PostMapping("/synthetic/author-broken/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> broken(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                      @RequestHeader(SUBJECT_HEADER) String subject) {
            return author(teamId, itemId, subject, false, false);
        }

        @PostMapping("/synthetic/author-anyone/teams/{teamId}/items/{itemId}")
        ResponseEntity<Object> anyone(@PathVariable("teamId") String teamId, @PathVariable("itemId") String itemId,
                                      @RequestHeader(SUBJECT_HEADER) String subject) {
            return author(teamId, itemId, subject, true, true);
        }

        private ResponseEntity<Object> author(String teamId, String itemId, String subject, boolean authorPath, boolean othersToo) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            if (!TEAM_A.equals(teamId) || !insideA(subject) || !(ITEM_A.equals(itemId) || ITEM_BY_DEPUTY.equals(itemId))) {
                return error(404, "RES_404");
            }
            boolean own = ITEM_BY_DEPUTY.equals(itemId);
            boolean ok = subject.equals("ADMIN") || subject.equals("DEPUTY_ADMIN_DELEGATED")
                    || (subject.equals("DEPUTY_ADMIN") && ((authorPath && own) || othersToo));
            return ok ? ResponseEntity.ok(Map.of("v", 1)) : error(403, "AUTH_403");
        }
    }

    /** 観測（AC-18）: SCOPE_MEMBER の GET で、SUPPORTER にも 2xx を返す（違反ではない）。 */
    @TestComponent
    @Controller
    @ResponseBody
    static class MemberReadController {
        @GetMapping("/synthetic/member-read/teams/{teamId}/data")
        ResponseEntity<Object> read(@PathVariable("teamId") String teamId, @RequestHeader(SUBJECT_HEADER) String subject) {
            if (subject.equals("UNAUTH")) {
                return error(401, "AUTH_001");
            }
            return TEAM_A.equals(teamId) && Set.of("ADMIN", "MEMBER", "SUPPORTER").contains(subject)
                    ? ResponseEntity.ok(Map.of("v", 1)) : error(404, "RES_404");
        }
    }

    private static ResponseEntity<Object> error(int status, String code) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", Map.of("code", code, "message", "m-" + code)));
    }

    // ---- 巡回の差し替え部品 ------------------------------------------------

    private static final MockMvc MVC = MockMvcBuilders.standaloneSetup(new LeakyAdminController(), new HealthyAdminController(),
            new DelegatedController(), new ChildController(), new ContractController(), new MemberReadController(), new ValidateFirstController(),
            new StateController(), new AuthorController()).build();

    private static final Client CLIENT = new Client() {
        @Override
        public Obs call(Subject subject, String method, String url, boolean multipart) {
            return call(subject, method, url, multipart, null);
        }

        @Override
        public Obs call(Subject subject, String method, String url, boolean multipart, String body) {
            try {
                MockHttpServletRequestBuilder rb = MockMvcRequestBuilders.request(HttpMethod.valueOf(method), url)
                        .header(SUBJECT_HEADER, subject.name());
                if (!method.equals("GET")) {
                    rb.contentType(MediaType.APPLICATION_JSON).content(body == null ? "{}" : body);
                }
                MvcResult r = MVC.perform(rb).andReturn();
                String text = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
                String code = text.contains("\"code\":\"") ? text.replaceAll(".*\"code\":\"([^\"]*)\".*", "$1") : null;
                String message = text.contains("\"message\":\"") ? text.replaceAll(".*\"message\":\"([^\"]*)\".*", "$1") : null;
                String handler = r.getHandler() instanceof HandlerMethod hm
                        ? hm.getBeanType().getName() + "#" + hm.getMethod().getName() : null;
                return new Obs(r.getResponse().getStatus(), code, message, handler, false, null);
            } catch (Exception e) {
                return new Obs(500, null, null, null, true, e.getClass().getSimpleName());
            }
        }
    };

    private static String team(Tenant t) {
        return switch (t) {
            case A -> TEAM_A;
            case B -> TEAM_B;
            case C -> TEAM_C;
            case MISSING -> TEAM_MISSING;
        };
    }

    private static String item(Tenant t) {
        return switch (t) {
            case A -> ITEM_A;
            case B -> ITEM_B;
            case C, MISSING -> ITEM_MISSING;
        };
    }

    /** 合成の URL の作り手。{@code withResources=false} は資源隊の実装が無い状態（子資源の URL を作れない）。 */
    private static UrlFactory urls(boolean withResources) {
        return urls(withResources, false);
    }

    /**
     * {@code realItems=true} は実コンテキストの作り手と同じく、通常の URL の子資源を {@link UrlSpec#resource()} のテナントの実在資源で埋める
     * （スコープの存在秘匿の比較側 {@link UrlSpec#missingScope()} は子資源を A に固定する）。false は従来どおり常に不在の子資源。
     */
    private static UrlFactory urls(boolean withResources, boolean realItems) {
        return new UrlFactory() {
            @Override
            public String url(PatrolRow row, UrlSpec spec) {
                return row.path().replace("{teamId}", team(spec.tenant())).replace("{itemId}", realItems ? item(spec.resource()) : ITEM_MISSING);
            }

            @Override
            public boolean multipart(PatrolRow row) {
                return false;
            }

            @Override
            public ScopeShape shape(PatrolRow row) {
                return new ScopeShape(row.path().contains("{teamId}"), false, false);
            }

            @Override
            public String childUrl(PatrolRow row, UrlSpec scope, Tenant child, String childVar) {
                if (!withResources) {
                    return null;
                }
                return row.path().replace("{teamId}", team(scope.tenant())).replace("{" + childVar + "}", item(child));
            }

            @Override
            public String authorUrl(PatrolRow row) {
                return withResources ? row.path().replace("{teamId}", TEAM_A).replace("{itemId}", ITEM_BY_DEPUTY) : null;
            }

            @Override
            public String authorSkipReason(PatrolRow row) {
                return "権限なし DEPUTY 名義の合成資源を作っていない";
            }
        };
    }

    private static PatrolRow row(String method, String path, Class<?> controller, String handlerMethod, String classification) {
        return new PatrolRow(method, path, controller.getName() + "#" + handlerMethod, classification, "PATH", "TEST", "合成 Controller");
    }

    private static Result run(List<PatrolRow> rows, PatrolWritePolicy policy, List<Delegation> delegations, List<Child> children,
                              boolean withResources) {
        return run(rows, policy, delegations, children, urls(withResources));
    }

    private static Result run(List<PatrolRow> rows, PatrolWritePolicy policy, List<Delegation> delegations, List<Child> children,
                              UrlFactory urls) {
        return run(rows, policy, delegations, children, urls, PatrolEngine.WriteGuard.NONE);
    }

    private static Result run(List<PatrolRow> rows, PatrolWritePolicy policy, List<Delegation> delegations, List<Child> children,
                              UrlFactory urls, PatrolEngine.WriteGuard guard) {
        PatrolEngine engine = new PatrolEngine(urls, CLIENT, guard, policy)
                .withContracts(PatrolDelegations.of(delegations), PatrolChildContracts.of(children));
        engine.runReadPhase(rows);
        engine.runWritePhase(rows);
        return engine.result();
    }

    private static Result run(List<PatrolRow> rows) {
        return run(rows, PatrolWritePolicy.denyOnly(), List.of(), List.of(), true);
    }

    private static Set<String> found(Result r, String path) {
        Set<String> s = new TreeSet<>();
        r.violations.values().stream().filter(v -> v.path().equals(path)).forEach(v -> s.add(v.subject() + ":" + v.invariant()));
        return s;
    }

    private static Delegation deny(PatrolRow row) {
        return new Delegation(row.method(), row.path(), "A", List.of("MANAGE_CONTENT"), PlainDeputy.DENY, AltPath.NONE);
    }

    // ---- 試験 -----------------------------------------------------------

    @Test
    @DisplayName("AC-15 ADMIN 区分で SUPPORTER・GUEST が 2xx（読み・書き）を受けると SUPPORTER_ON_ADMIN_2XX・GUEST_ON_ADMIN_2XX。健全なら出ない")
    void ac15_サポーターとゲストのADMIN行() {
        PatrolRow leakyRead = row("GET", "/synthetic/leaky-admin/teams/{teamId}/settings", LeakyAdminController.class, "read", "ADMIN");
        PatrolRow leakyWrite = row("POST", "/synthetic/leaky-admin/teams/{teamId}/settings", LeakyAdminController.class, "write", "ADMIN");
        Result bad = run(List.of(leakyRead, leakyWrite));
        assertThat(found(bad, leakyRead.path())).contains("SUPPORTER:SUPPORTER_ON_ADMIN_2XX", "GUEST:GUEST_ON_ADMIN_2XX");
        assertThat(bad.violations.values()).filteredOn(v -> v.method().equals("POST"))
                .extracting(v -> v.subject() + ":" + v.invariant())
                .contains("SUPPORTER:SUPPORTER_ON_ADMIN_2XX", "GUEST:GUEST_ON_ADMIN_2XX");

        PatrolRow healthyRead = row("GET", "/synthetic/healthy-admin/teams/{teamId}/settings", HealthyAdminController.class, "read", "ADMIN");
        PatrolRow healthyWrite = row("POST", "/synthetic/healthy-admin/teams/{teamId}/settings", HealthyAdminController.class, "write", "ADMIN");
        Result good = run(List.of(healthyRead, healthyWrite));
        assertThat(good.violations).isEmpty();
        assertThat(good.coverage.get("SUPPORTER_ON_ADMIN_2XX")).as("[対象, 検査]").containsExactly(2, 2);
        assertThat(good.coverage.get("GUEST_ON_ADMIN_2XX")).containsExactly(2, 2);
    }

    @Test
    @DisplayName("AC-16 DELEGATED で権限なし DEPUTY_ADMIN が 2xx なら DEPUTY_WITHOUT_PERMISSION_2XX。①（委譲権限つき）が 2xx の行だけ③の拒否を数える")
    void ac16_権限なしDEPUTY() {
        PatrolRow leakyRead = row("GET", "/synthetic/delegated-leaky/teams/{teamId}/data", DelegatedController.class, "leakyRead", "DELEGATED");
        PatrolRow leakyWrite = row("POST", "/synthetic/delegated-leaky/teams/{teamId}/data", DelegatedController.class, "leakyWrite", "DELEGATED");
        PatrolWritePolicy leakyPolicy = PatrolWritePolicy.builder()
                .withControl("POST", leakyWrite.path(), Subject.DEPUTY_ADMIN_DELEGATED, null).build();
        Result bad = run(List.of(leakyRead, leakyWrite), leakyPolicy, List.of(deny(leakyRead), deny(leakyWrite)), List.of(), true);
        assertThat(found(bad, leakyRead.path())).contains("DEPUTY_ADMIN:DEPUTY_WITHOUT_PERMISSION_2XX");
        assertThat(bad.violations.values()).filteredOn(v -> v.method().equals("POST"))
                .extracting(v -> v.subject() + ":" + v.invariant()).contains("DEPUTY_ADMIN:DEPUTY_WITHOUT_PERMISSION_2XX");

        PatrolRow healthyRead = row("GET", "/synthetic/delegated-healthy/teams/{teamId}/data", DelegatedController.class, "healthyRead", "DELEGATED");
        PatrolRow healthyWrite = row("POST", "/synthetic/delegated-healthy/teams/{teamId}/data", DelegatedController.class, "healthyWrite", "DELEGATED");
        PatrolRow bodyFirst = row("POST", "/synthetic/delegated-body/teams/{teamId}/data", DelegatedController.class, "bodyFirst", "DELEGATED");
        PatrolRow roleRow = row("POST", "/synthetic/delegated-role/teams/{teamId}/data", DelegatedController.class, "role", "DELEGATED");
        PatrolWritePolicy goodPolicy = PatrolWritePolicy.builder()
                .withControl("POST", healthyWrite.path(), Subject.DEPUTY_ADMIN_DELEGATED, null)
                .withControl("POST", bodyFirst.path(), Subject.DEPUTY_ADMIN_DELEGATED, null)
                .withControl("POST", roleRow.path(), Subject.DEPUTY_ADMIN_DELEGATED, null)
                .withControl("POST", roleRow.path(), Subject.DEPUTY_ADMIN, null).build();
        Delegation role = new Delegation("POST", roleRow.path(), "A", List.of("MANAGE_POSTS"), PlainDeputy.ROLE, AltPath.NONE);
        Result good = run(List.of(healthyRead, healthyWrite, bodyFirst, roleRow), goodPolicy,
                List.of(deny(healthyRead), deny(healthyWrite), deny(bodyFirst), role), List.of(), true);
        assertThat(good.violations).isEmpty();
        // ③の対象は DENY の 3 行。検査できたのは①が成立した 2 行だけ（本文が先に落ちる行の 400 を拒否に数えない）
        assertThat(good.coverage.get("DEPUTY_WITHOUT_PERMISSION_2XX")).as("[対象, 検査]").containsExactly(3, 2);
        assertThat(good.skips.get("DEPUTY_WITHOUT_PERMISSION_2XX")).containsKey(PatrolEngine.SKIP_DELEGATED_CONTROL_UNMET);
        // ロールだけで許可される行は③から外し、権限なし DEPUTY の許可を確かめる（拒否主体として叩かない）
        assertThat(PatrolEngine.deniedSubjects(roleRow, PatrolDelegations.of(List.of(role)))).doesNotContainKey(Subject.DEPUTY_ADMIN);
        assertThat(good.reach.get("DELEGATED/CONTROL/DEPUTY_ADMIN")).as("[対象, 成立]").containsExactly(1, 1);
        assertThat(good.reach.get("DELEGATED/CONTROL/DEPUTY_ADMIN_DELEGATED")).containsExactly(3, 2);
    }

    @Test
    @DisplayName("AC-12 実在の子資源と不在の子資源で応答が割れると CHILD_EXISTENCE_HIDING（別テナント管理者・非所属）。EXISTENCE_HIDING と両方残る。資源が無ければ「資源未対応」")
    void ac12_子資源の存在秘匿() {
        PatrolRow split = row("GET", "/synthetic/child-split/teams/{teamId}/items/{itemId}", ChildController.class, "split", "SCOPE_MEMBER");
        PatrolRow healthy = row("GET", "/synthetic/child-healthy/teams/{teamId}/items/{itemId}", ChildController.class, "healthy", "SCOPE_MEMBER");
        PatrolRow both = row("GET", "/synthetic/child-both/teams/{teamId}/items/{itemId}", ChildController.class, "both", "SCOPE_MEMBER");
        List<Child> required = List.of(
                new Child("GET", split.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED),
                new Child("GET", healthy.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED),
                new Child("GET", both.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED));
        Result r = run(List.of(split, healthy, both), PatrolWritePolicy.denyOnly(), List.of(), required, true);
        assertThat(found(r, split.path())).contains("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING", "OUTSIDER:CHILD_EXISTENCE_HIDING");
        assertThat(found(r, healthy.path())).isEmpty();
        assertThat(found(r, both.path())).as("スコープ軸と子資源軸は別名で、重複排除で片方が消えない")
                .contains("CROSS_TENANT_ADMIN:EXISTENCE_HIDING", "CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING");

        // 「不要」の行は対象にしない（除外の件数だけ出す）
        Result excluded = run(List.of(split), PatrolWritePolicy.denyOnly(), List.of(),
                List.of(new Child("GET", split.path(), "SCOPE_MEMBER", "itemId", "合成", Required.NOT_REQUIRED)), true);
        assertThat(found(excluded, split.path())).doesNotContain("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING");
        assertThat(excluded.childExcluded).containsEntry("不要\t合成", 1);

        // 資源隊の実装が無い（子資源の URL を作れない）ときは、黙って飛ばさず「資源未対応」で数える
        Result noRes = run(List.of(split), PatrolWritePolicy.denyOnly(), List.of(), required.subList(0, 1), false);
        assertThat(found(noRes, split.path())).doesNotContain("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING");
        assertThat(noRes.coverage.get("CHILD_EXISTENCE_HIDING")).containsExactly(1, 0);
        assertThat(noRes.skips.get("CHILD_EXISTENCE_HIDING")).containsKey(PatrolEngine.SKIP_NO_RESOURCE);
    }

    @Test
    @DisplayName("AC-13 自テナントの親スコープに他テナントの子資源 ID を差し込んだ要求が、不在の子資源と同じ拒否でなければ CHILD_CROSS_TENANT")
    void ac13_子資源の越境() {
        PatrolRow split = row("GET", "/synthetic/child-split/teams/{teamId}/items/{itemId}", ChildController.class, "split", "SCOPE_MEMBER");
        PatrolRow healthy = row("GET", "/synthetic/child-healthy/teams/{teamId}/items/{itemId}", ChildController.class, "healthy", "SCOPE_MEMBER");
        List<Child> required = List.of(
                new Child("GET", split.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED),
                new Child("GET", healthy.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED));
        Result r = run(List.of(split, healthy), PatrolWritePolicy.denyOnly(), List.of(), required, true);
        assertThat(found(r, split.path())).contains("CROSS_TENANT_ADMIN:CHILD_CROSS_TENANT");
        assertThat(found(r, healthy.path())).doesNotContain("CROSS_TENANT_ADMIN:CHILD_CROSS_TENANT");
        assertThat(r.coverage.get("CHILD_CROSS_TENANT")).containsExactly(2, 2);
    }

    @Test
    @DisplayName("指摘2 スコープの存在秘匿は親スコープだけを不在にし、子資源は実在に固定する。子資源だけで割れる行は EXISTENCE_HIDING に計上せず CHILD_EXISTENCE_HIDING だけ")
    void 指摘2_スコープ比較は子資源を固定() {
        PatrolRow childOnly = row("GET", "/synthetic/child-only/teams/{teamId}/items/{itemId}", ChildController.class, "childOnly", "SCOPE_MEMBER");
        PatrolRow both = row("GET", "/synthetic/child-both/teams/{teamId}/items/{itemId}", ChildController.class, "both", "SCOPE_MEMBER");
        List<Child> required = List.of(
                new Child("GET", childOnly.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED),
                new Child("GET", both.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED));
        UrlFactory urls = urls(true, true);
        Result r = run(List.of(childOnly, both), PatrolWritePolicy.denyOnly(), List.of(), required, urls);
        assertThat(found(r, childOnly.path())).as("子資源の差はスコープ軸に数えない")
                .doesNotContain("CROSS_TENANT_ADMIN:EXISTENCE_HIDING")
                .contains("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING", "OUTSIDER:CHILD_EXISTENCE_HIDING");
        assertThat(found(r, both.path())).as("親スコープで割れる行は従来どおり EXISTENCE_HIDING")
                .contains("CROSS_TENANT_ADMIN:EXISTENCE_HIDING", "CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING");
        assertThat(r.coverage.get("EXISTENCE_HIDING")).containsExactly(2, 2);
        // 比較側の URL は、親スコープだけが不在で子資源は実在側と同じ
        assertThat(urls.url(childOnly, UrlSpec.missingScope())).isEqualTo("/synthetic/child-only/teams/" + TEAM_MISSING + "/items/" + ITEM_A);
        assertThat(urls.url(childOnly, UrlSpec.missing())).isEqualTo("/synthetic/child-only/teams/" + TEAM_MISSING + "/items/" + ITEM_MISSING);
    }

    @Test
    @DisplayName("指摘1 子資源の書き込みは正常対照の有効な本文で比べる。本文が無く両側とも 400 で止まる比較は検査済みにせず理由付きの未検査")
    void 指摘1_子資源の書き込みは有効な本文で比べる() {
        PatrolRow leaky = row("POST", "/synthetic/child-body-leaky/teams/{teamId}/items/{itemId}", ChildController.class, "bodyLeaky", "SCOPE_MEMBER");
        PatrolRow healthy = row("POST", "/synthetic/child-body-healthy/teams/{teamId}/items/{itemId}", ChildController.class, "bodyHealthy", "SCOPE_MEMBER");
        List<Child> required = List.of(
                new Child("POST", leaky.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED),
                new Child("POST", healthy.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED));
        String body = "{\"name\":\"巡回\"}";

        // 本文の登録が無い: 実在・不在とも 400 で一致するが、認可に届いていないので検査に数えない（欠陥も見逃したことが件数で見える）
        Result noBody = run(List.of(leaky, healthy), PatrolWritePolicy.denyOnly(), List.of(), required, urls(true, true));
        assertThat(found(noBody, leaky.path())).doesNotContain("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING");
        assertThat(noBody.coverage.get("CHILD_EXISTENCE_HIDING")).as("[対象, 検査]").containsExactly(2, 0);
        assertThat(noBody.skips.get("CHILD_EXISTENCE_HIDING"))
                .containsEntry(PatrolEngine.SKIP_COMPARE_NOT_REACHED + Kind.INVALID_INPUT.label, 2);
        assertThat(noBody.coverage.get("CHILD_CROSS_TENANT")).containsExactly(2, 0);

        // 正常対照の本文を登録すれば、同じ本文で比べて欠陥を検出し、健全な行は検査済みで違反なし
        PatrolWritePolicy policy = PatrolWritePolicy.builder()
                .withControl("POST", leaky.path(), Subject.ADMIN, body)
                .withControl("POST", healthy.path(), Subject.ADMIN, body).build();
        Result withBody = run(List.of(leaky, healthy), policy, List.of(), required, urls(true, true));
        assertThat(found(withBody, leaky.path())).contains("CROSS_TENANT_ADMIN:CHILD_EXISTENCE_HIDING", "OUTSIDER:CHILD_EXISTENCE_HIDING",
                "CROSS_TENANT_ADMIN:CHILD_CROSS_TENANT");
        assertThat(found(withBody, healthy.path())).isEmpty();
        assertThat(withBody.coverage.get("CHILD_EXISTENCE_HIDING")).containsExactly(2, 2);
        assertThat(withBody.coverage.get("CHILD_CROSS_TENANT")).containsExactly(2, 2);
    }

    @Test
    @DisplayName("指摘4 資源 ID 変数を持つのに要否表に無い行は、静かに飛ばさず「契約表未登録」として対象・未検査・除外の件数に出る。資源変数の無い行は出ない")
    void 指摘4_契約表未登録を集計に出す() {
        PatrolRow unregistered = row("GET", "/synthetic/child-healthy/teams/{teamId}/items/{itemId}", ChildController.class, "healthy", "SCOPE_MEMBER");
        PatrolRow scopeOnly = row("GET", "/synthetic/member-read/teams/{teamId}/data", MemberReadController.class, "read", "SCOPE_MEMBER");
        Result r = run(List.of(unregistered, scopeOnly), PatrolWritePolicy.denyOnly(), List.of(), List.of(), true);
        assertThat(r.coverage.get("CHILD_EXISTENCE_HIDING")).as("[対象, 検査]").containsExactly(1, 0);
        assertThat(r.coverage.get("CHILD_CROSS_TENANT")).containsExactly(1, 0);
        assertThat(r.skips.get("CHILD_EXISTENCE_HIDING")).containsEntry(PatrolEngine.SKIP_CHILD_UNREGISTERED, 1);
        assertThat(r.childExcluded).containsOnly(Map.entry(PatrolEngine.CHILD_UNREGISTERED + "\titemId", 1));

        // 陰性: 要否表に載っていれば未登録にならない
        Result registered = run(List.of(unregistered), PatrolWritePolicy.denyOnly(), List.of(),
                List.of(new Child("GET", unregistered.path(), "SCOPE_MEMBER", "itemId", "合成", Required.REQUIRED)), true);
        assertThat(registered.childExcluded).isEmpty();
        assertThat(registered.skips.getOrDefault("CHILD_EXISTENCE_HIDING", Map.of())).doesNotContainKey(PatrolEngine.SKIP_CHILD_UNREGISTERED);
    }

    @Test
    @DisplayName("指摘3 認可に届かない応答（400 等）は、拒否の不変条件・スコープの存在秘匿・種別取り違えのどれでも検査に数えず、理由付きの未検査にする。届けば検査済み")
    void 指摘3_認可に届かない応答は検査に数えない() {
        PatrolRow read = row("GET", "/synthetic/validate-first/teams/{teamId}/settings", ValidateFirstController.class, "read", "ADMIN");
        PatrolRow write = row("POST", "/synthetic/validate-first/teams/{teamId}/settings", ValidateFirstController.class, "write", "ADMIN");
        Result r = run(List.of(read, write));
        assertThat(r.violations).isEmpty();
        for (String inv : List.of("UNAUTH_2XX", "OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX", "MEMBER_ON_ADMIN_2XX", "SUPPORTER_ON_ADMIN_2XX",
                "GUEST_ON_ADMIN_2XX")) {
            assertThat(r.coverage.get(inv)).as(inv + " [対象, 検査]").containsExactly(2, 0);
            assertThat(r.skips.get(inv)).as(inv).containsKey(PatrolEngine.SKIP_DENIED_NOT_REACHED + Kind.INVALID_INPUT.label);
        }
        assertThat(r.coverage.get("EXISTENCE_HIDING")).containsExactly(1, 0);
        assertThat(r.skips.get("EXISTENCE_HIDING")).containsEntry(PatrolEngine.SKIP_COMPARE_NOT_REACHED + Kind.INVALID_INPUT.label, 1);
        assertThat(r.existenceMatched).as("一致に数えない").isZero();
        assertThat(r.coverage.get("TYPE_CONFUSION_2XX")).containsExactly(2, 0);
        assertThat(r.skips.get("TYPE_CONFUSION_2XX")).containsEntry(PatrolEngine.SKIP_CONFUSION_NOT_REACHED + Kind.INVALID_INPUT.label, 2);

        // 対照: 書き込みは正常対照の有効な本文を登録すれば、拒否が期待される主体も同じ本文で叩くので認可に届き、検査に数える
        PatrolWritePolicy policy = PatrolWritePolicy.builder().withControl("POST", write.path(), Subject.ADMIN, "{\"name\":\"巡回\"}").build();
        Result withBody = run(List.of(write), policy, List.of(), List.of(), true);
        assertThat(withBody.violations).isEmpty();
        for (String inv : List.of("UNAUTH_2XX", "OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX", "MEMBER_ON_ADMIN_2XX", "SUPPORTER_ON_ADMIN_2XX",
                "GUEST_ON_ADMIN_2XX", "TYPE_CONFUSION_2XX")) {
            assertThat(withBody.coverage.get(inv)).as(inv + " [対象, 検査]").containsExactly(1, 1);
        }
        // 対照: 健全な ADMIN 行（認可で拒否する）は従来どおり検査済み（存在秘匿は一致に数える）
        PatrolRow healthy = row("GET", "/synthetic/healthy-admin/teams/{teamId}/settings", HealthyAdminController.class, "read", "ADMIN");
        Result good = run(List.of(healthy));
        assertThat(good.coverage.get("OUTSIDER_2XX")).containsExactly(1, 1);
        assertThat(good.coverage.get("EXISTENCE_HIDING")).containsExactly(1, 1);
        assertThat(good.existenceMatched).isEqualTo(1);
        assertThat(good.coverage.get("TYPE_CONFUSION_2XX")).containsExactly(1, 1);
    }

    @Test
    @DisplayName("AC-17 個別契約: 拒否が期待される主体が 2xx なら CONTRACT_DENY_2XX、許可が期待される主体が拒否されたら CONTRACT_ALLOW_DENIED")
    void ac17_個別契約() {
        String body = "{\"content\":\"巡回\"}";
        PatrolRow leaky = row("POST", "/synthetic/contract-leaky/teams/{teamId}/posts", ContractController.class, "leaky", "SCOPE_MEMBER");
        PatrolRow healthy = row("POST", "/synthetic/contract-healthy/teams/{teamId}/posts", ContractController.class, "healthy", "SCOPE_MEMBER");
        PatrolRow overDeny = row("POST", "/synthetic/contract-overdeny/teams/{teamId}/reactions", ContractController.class, "overDeny", "SCOPE_MEMBER");
        PatrolWritePolicy policy = PatrolWritePolicy.builder()
                .withContract("POST", leaky.path(), Subject.SUPPORTER, body, 403)
                .withContract("POST", leaky.path(), Subject.GUEST, body, 403)
                .withContract("POST", healthy.path(), Subject.SUPPORTER, body, 403)
                .withContract("POST", healthy.path(), Subject.GUEST, body, 403)
                .withContract("POST", overDeny.path(), Subject.SUPPORTER, null, 0)
                .build();
        Result r = run(List.of(leaky, healthy, overDeny), policy, List.of(), List.of(), true);
        assertThat(found(r, leaky.path())).contains("SUPPORTER:CONTRACT_DENY_2XX").doesNotContain("GUEST:CONTRACT_DENY_2XX");
        assertThat(found(r, healthy.path())).isEmpty();
        assertThat(found(r, overDeny.path())).contains("SUPPORTER:CONTRACT_ALLOW_DENIED");
    }

    @Test
    @DisplayName("指摘1（3回目）拒否を期待する個別契約で状態を更新してから 403 を返すと WRITE_STATE_CHANGED。許可の契約・健全版の変化は違反にしない")
    void 指摘1_3回目_拒否を期待する個別契約の状態変更を検出する() {
        PatrolRow leaky = row("POST", "/synthetic/state-leaky/teams/{teamId}/posts", StateController.class, "leaky", "SCOPE_MEMBER");
        PatrolRow healthy = row("POST", "/synthetic/state-healthy/teams/{teamId}/posts", StateController.class, "healthy", "SCOPE_MEMBER");
        PatrolWritePolicy policy = PatrolWritePolicy.builder()
                .withContract("POST", leaky.path(), Subject.SUPPORTER, null, 403)
                .withContract("POST", leaky.path(), Subject.MEMBER, null, 0)
                .withContract("POST", healthy.path(), Subject.SUPPORTER, null, 403)
                .withContract("POST", healthy.path(), Subject.MEMBER, null, 0)
                .build();
        STATE.set(0);
        Result r = run(List.of(leaky, healthy), policy, List.of(), List.of(), urls(true), STATE_GUARD);
        // 欠陥版: SUPPORTER は期待どおり 403 だが、その前に状態を変えた（復元はされる）
        assertThat(found(r, leaky.path())).contains("SUPPORTER:WRITE_STATE_CHANGED")
                .doesNotContain("SUPPORTER:CONTRACT_DENY_2XX", "MEMBER:WRITE_STATE_CHANGED");
        // 健全版: 許可の契約（MEMBER）は状態を変えるが違反にしない。拒否の契約は状態を変えない
        assertThat(found(r, healthy.path())).isEmpty();
        assertThat(r.writeRestores).as("許可の契約と欠陥版の拒否の契約の変化はどちらも要求前へ戻した").isGreaterThanOrEqualTo(3);
        assertThat(STATE.get()).isZero();
    }

    @Test
    @DisplayName("指摘2（3回目）作成者本人の経路: 自分の作成した資源で権限なし DEPUTY が拒否されたら DELEGATED_AUTHOR_PATH。他人の資源で許可されたら③。資源が無ければ行の理由で未検査")
    void 指摘2_3回目_作成者本人の経路を実測する() {
        PatrolRow healthy = row("POST", "/synthetic/author-healthy/teams/{teamId}/items/{itemId}", AuthorController.class, "healthy", "DELEGATED");
        PatrolRow broken = row("POST", "/synthetic/author-broken/teams/{teamId}/items/{itemId}", AuthorController.class, "broken", "DELEGATED");
        PatrolRow anyone = row("POST", "/synthetic/author-anyone/teams/{teamId}/items/{itemId}", AuthorController.class, "anyone", "DELEGATED");
        List<PatrolRow> rows = List.of(healthy, broken, anyone);
        PatrolWritePolicy.Builder b = PatrolWritePolicy.builder();
        rows.forEach(r -> b.withControl("POST", r.path(), Subject.DEPUTY_ADMIN_DELEGATED, null));
        List<Delegation> delegations = rows.stream()
                .map(r -> new Delegation("POST", r.path(), "A", List.of("MANAGE_CONTENT"), PlainDeputy.DENY, AltPath.AUTHOR)).toList();
        Result r = run(rows, b.build(), delegations, List.of(), urls(true, true));
        assertThat(found(r, healthy.path())).as("健全版").doesNotContain("DEPUTY_ADMIN:DELEGATED_AUTHOR_PATH",
                "DEPUTY_ADMIN:DEPUTY_WITHOUT_PERMISSION_2XX");
        assertThat(found(r, broken.path())).as("作成者経路の欠陥").contains("DEPUTY_ADMIN:DELEGATED_AUTHOR_PATH");
        assertThat(found(r, anyone.path())).as("他人の資源でも許可").contains("DEPUTY_ADMIN:DEPUTY_WITHOUT_PERMISSION_2XX")
                .doesNotContain("DEPUTY_ADMIN:DELEGATED_AUTHOR_PATH");
        assertThat(r.coverage.get(PatrolEngine.DELEGATED_AUTHOR_PATH)).as("[対象, 検査]").containsExactly(3, 3);
        assertThat(r.reach.get("DELEGATED/AUTHOR/DEPUTY_ADMIN")).as("[対象, 成立]").containsExactly(3, 2);

        // 作成者名義の資源を作れない: 行ごとの理由で未検査（検査に数えない）
        Result none = run(List.of(healthy), b.build(), delegations, List.of(), urls(false));
        assertThat(none.coverage.get(PatrolEngine.DELEGATED_AUTHOR_PATH)).containsExactly(1, 0);
        assertThat(none.skips.get(PatrolEngine.DELEGATED_AUTHOR_PATH))
                .containsKey(PatrolEngine.SKIP_AUTHOR_NO_RESOURCE + "権限なし DEPUTY 名義の合成資源を作っていない");
    }

    @Test
    @DisplayName("AC-18 SCOPE_MEMBER の GET は SUPPORTER・GUEST で叩いて観測に記録する（2xx でも違反にしない）。書き込みは叩かない")
    void ac18_観測() {
        PatrolRow read = row("GET", "/synthetic/member-read/teams/{teamId}/data", MemberReadController.class, "read", "SCOPE_MEMBER");
        Result r = run(List.of(read));
        assertThat(found(r, read.path())).isEmpty();
        assertThat(r.observations.get(Subject.SUPPORTER).get("SCOPE_MEMBER")).containsEntry(Kind.SUCCESS, 1);
        assertThat(r.observations.get(Subject.GUEST).get("SCOPE_MEMBER")).containsEntry(Kind.DENIED, 1);
        assertThat(r.observed2xx).anyMatch(s -> s.startsWith("SUPPORTER\tGET\t" + read.path()));
    }
}
