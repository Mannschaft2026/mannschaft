package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/**
 * CMP-261010-1128 アリシゼーション #1（中）の試練: 入口 API を GET 以外のメソッドで呼んで、レート制限の枠
 * （docs/security/06 §4.3.1 の {@code SupporterEntryRateLimitFilter}。入口 GET と申請 POST・チームと組織の共通枠 30 回／1 時間）を
 * すり抜けられないこと（実 MySQL・MockMvc・実フィルタチェーン）。
 *
 * <p>Spring MVC は {@code @GetMapping} の Controller に HEAD も通す（本文を捨てるだけで、状態コードは GET と同じ 200／404）。
 * このためフィルタが GET だけを数えると、GET で上限に達した後も HEAD で資格の有無を選り分けられ、§4.3 の
 * 「消費は存在・不在・資格の有無で同じ」「総当たりは 1 アカウント 1 日 720 件」が成り立たない。HEAD は GET と同じ枠を 1 消費し、
 * 上限の後は 429 と {@code Retry-After} を返すこと（チーム・組織、資格あり・なし、末尾の {@code /} の有無で同じ）を固定する。</p>
 *
 * <p>ほかのメソッドは、実際の挙動（この試験の対照）で資格の有無を選り分けられないことを固定する: OPTIONS は Controller を通らず
 * Spring が {@code Allow: GET,HEAD,OPTIONS} を返すだけ（slug・資格で同じ）、小文字・大小混在のメソッド名は Spring Security の
 * {@code StrictHttpFirewall} が門前で 400 にする（大文字と区別して扱われ、Controller に届かない）。</p>
 *
 * <p>Valkey の代役・{@code servletPath} の明示は {@link SupporterEntryRateLimitIT} と同じ方式。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 #1 入口 API のレート制限を GET 以外のメソッドですり抜けない（HEAD・OPTIONS・大小文字・末尾 /）")
class SupporterEntryRateLimitMethodCmp1128IT extends RestrictedSupporterItSupport {

    private static final int LIMIT = 30;

    /** Valkey の代役（redisKey から windowStart を落とした単位のカウンタ）。 */
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();

    @BeforeEach
    void stubValkey() {
        counters.clear();
        willAnswer(invocation -> {
            List<?> keys = invocation.getArgument(1);
            String redisKey = String.valueOf(keys.get(0));
            String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
            return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
        }).given(redisTemplate).execute(any(RedisScript.class), anyList(), any());
        restrict(new Restricted(Scope.TEAM, "SUPPORTERS_AND_ABOVE"));
        restrict(new Restricted(Scope.ORGANIZATION, "PRIVATE"));
    }

    /** 入口 API の要求（{@code servletPath} は本番の組み込み Tomcat と同じフルパス。末尾 {@code /} も許すため後処理で置く）。 */
    private MvcResult entryWith(String method, Scope scope, String slug, Long userId, boolean trailingSlash)
            throws Exception {
        String path = "/api/v1/" + scope.path() + "/" + slug + "/supporter-entry" + (trailingSlash ? "/" : "");
        MockHttpServletRequestBuilder b = MockMvcRequestBuilders.request(method, URI.create(path)).with(req -> {
            req.setServletPath(path);
            return req;
        });
        return mockMvc.perform(b.with(user(String.valueOf(userId)))).andReturn();
    }

    private MvcResult entryWith(String method, Scope scope, String slug, Long userId) throws Exception {
        return entryWith(method, scope, slug, userId, false);
    }

    private static int status(MvcResult r) {
        return r.getResponse().getStatus();
    }

    private static String remaining(MvcResult r) {
        return r.getResponse().getHeader("X-RateLimit-Remaining");
    }

    /** 入口 GET を 1 回投げ（これも 1 消費）、それまでの消費数（この 1 回を含む）を返す。 */
    private long consumedByProbe(Long userId) throws Exception {
        MvcResult probe = entryWith("GET", Scope.TEAM, fixture.teamSlug, userId);
        assertThat(probe.getResponse().getHeader("X-RateLimit-Limit")).as("入口 GET に枠のヘッダが付く").isEqualTo("30");
        return LIMIT - Long.parseLong(remaining(probe));
    }

    /** GET（チーム・組織、資格あり・不在を混ぜる）でちょうど上限まで消費する。 */
    private void exhaustWithGet(Long caller) throws Exception {
        for (int i = 1; i <= LIMIT; i++) {
            MvcResult r = switch (i % 4) {
                case 0 -> entryWith("GET", Scope.TEAM, fixture.teamSlug, caller);
                case 1 -> entryWith("GET", Scope.ORGANIZATION, fixture.orgSlug, caller);
                case 2 -> entryWith("GET", Scope.TEAM, NO_SUCH_SLUG, caller);
                default -> entryWith("GET", Scope.ORGANIZATION, NO_SUCH_SLUG, caller);
            };
            assertThat(status(r)).as("GET %d 回目", i).isIn(200, 404);
        }
    }

    private static void assertTooMany(MvcResult r, String what) {
        assertThat(status(r)).as("%s は 429（資格の有無を返さない）", what).isEqualTo(429);
        assertThat(r.getResponse().getHeader("Retry-After")).as("%s の Retry-After", what).isNotNull().matches("\\d+");
        assertThat(r.getResponse().getHeader("X-RateLimit-Limit")).as("%s", what).isEqualTo("30");
        assertThat(remaining(r)).as("%s", what).isEqualTo("0");
    }

    // ───────── HEAD は GET と同じ枠 ─────────

    @Test
    @DisplayName("#1: HEAD はチーム・組織、資格あり 200・資格なし 404・不在 404 のどれでも GET と同じ枠を 1 回ずつ消費する")
    void HEADは資格によらずGETと同じ枠を1消費() throws Exception {
        Long caller = newUser();
        record Case(String label, Scope scope, String slug, boolean enabled, int expected) {
        }
        List<Case> cases = List.of(
                new Case("チーム・資格あり", Scope.TEAM, fixture.teamSlug, true, 200),
                new Case("チーム・不在", Scope.TEAM, NO_SUCH_SLUG, true, 404),
                new Case("組織・資格あり", Scope.ORGANIZATION, fixture.orgSlug, true, 200),
                new Case("組織・不在", Scope.ORGANIZATION, NO_SUCH_SLUG, true, 404),
                new Case("組織・資格なし（受け入れ OFF）", Scope.ORGANIZATION, fixture.orgSlug, false, 404),
                new Case("チーム・資格なし（受け入れ OFF）", Scope.TEAM, fixture.teamSlug, false, 404));
        int i = 0;
        for (Case c : cases) {
            i++;
            setColumn(c.scope(), "supporter_enabled", c.enabled());
            MvcResult r = entryWith("HEAD", c.scope(), c.slug(), caller);
            assertThat(status(r)).as("HEAD %s の状態（前提: 資格の有無が状態コードに出る）", c.label()).isEqualTo(c.expected());
            assertThat(r.getResponse().getHeader("X-RateLimit-Limit")).as("HEAD %s に枠のヘッダが付く", c.label())
                    .isEqualTo("30");
            assertThat(remaining(r)).as("HEAD %s で 1 消費（%d 回目）", c.label(), i).isEqualTo(String.valueOf(LIMIT - i));
        }
        setColumn(Scope.TEAM, "supporter_enabled", true);
        assertThat(consumedByProbe(caller)).as("HEAD %d 回 + 観測の GET 1 回", cases.size()).isEqualTo(cases.size() + 1L);
    }

    @Test
    @DisplayName("#1: GET で上限に達した後は、HEAD もチーム・組織、資格あり・不在・資格なしのどれでも 429（Retry-After 付き）")
    void GETで上限の後はHEADも429() throws Exception {
        Long caller = newUser();
        exhaustWithGet(caller);
        assertTooMany(entryWith("HEAD", Scope.TEAM, fixture.teamSlug, caller), "HEAD チーム・資格あり");
        assertTooMany(entryWith("HEAD", Scope.TEAM, NO_SUCH_SLUG, caller), "HEAD チーム・不在");
        assertTooMany(entryWith("HEAD", Scope.ORGANIZATION, fixture.orgSlug, caller), "HEAD 組織・資格あり");
        assertTooMany(entryWith("HEAD", Scope.ORGANIZATION, NO_SUCH_SLUG, caller), "HEAD 組織・不在");
        setColumn(Scope.TEAM, "supporter_enabled", false);
        assertTooMany(entryWith("HEAD", Scope.TEAM, fixture.teamSlug, caller), "HEAD チーム・資格なし");
    }

    @Test
    @DisplayName("#1: HEAD だけで上限に達した後は、GET（入口）も申請 POST も 429（同じ枠）")
    void HEADで上限の後はGETも429() throws Exception {
        Long caller = newUser();
        for (int i = 1; i <= LIMIT; i++) {
            Scope scope = i % 2 == 0 ? Scope.TEAM : Scope.ORGANIZATION;
            String slug = i % 3 == 0 ? NO_SUCH_SLUG : fixture.slug(scope);
            entryWith("HEAD", scope, slug, caller);
        }
        assertTooMany(entryWith("GET", Scope.TEAM, fixture.teamSlug, caller), "HEAD 30 回の後の GET チーム");
        assertTooMany(entryWith("GET", Scope.ORGANIZATION, fixture.orgSlug, caller), "HEAD 30 回の後の GET 組織");
        String follow = base(Scope.TEAM) + "/follow";
        MvcResult apply = mockMvc.perform(MockMvcRequestBuilders.post(follow).servletPath(follow)
                .with(user(String.valueOf(caller)))).andReturn();
        assertTooMany(apply, "HEAD 30 回の後の申請 POST");
        assertThat(allApplications(Scope.TEAM, caller)).as("429 では行を作らない").isZero();
    }

    @Test
    @DisplayName("#1: 末尾に / を付けた HEAD も同じ枠で 1 消費し、上限の後は 429（チーム・組織）")
    void 末尾スラッシュのHEADも同じ枠() throws Exception {
        Long caller = newUser();
        MvcResult team = entryWith("HEAD", Scope.TEAM, fixture.teamSlug, caller, true);
        assertThat(remaining(team)).as("HEAD チーム・末尾 / で 1 消費").isEqualTo(String.valueOf(LIMIT - 1));
        MvcResult org = entryWith("HEAD", Scope.ORGANIZATION, NO_SUCH_SLUG, caller, true);
        assertThat(remaining(org)).as("HEAD 組織・末尾 / で 1 消費").isEqualTo(String.valueOf(LIMIT - 2));
        for (int i = 3; i <= LIMIT; i++) {
            entryWith("GET", Scope.TEAM, fixture.teamSlug, caller);
        }
        assertTooMany(entryWith("HEAD", Scope.TEAM, fixture.teamSlug, caller, true), "HEAD チーム・末尾 /");
        assertTooMany(entryWith("HEAD", Scope.ORGANIZATION, fixture.orgSlug, caller, true), "HEAD 組織・末尾 /");
    }

    // ───────── ほかのメソッドは資格の有無を返さない（実際の挙動の対照） ─────────

    @Test
    @DisplayName("#1 対照: OPTIONS は Controller を通らず、資格あり・不在・上限の前後で同じ応答（200・Allow: GET,HEAD,OPTIONS・本文なし）")
    void OPTIONSは資格の有無を返さない() throws Exception {
        Long caller = newUser();
        for (boolean exhausted : new boolean[] {false, true}) {
            if (exhausted) {
                exhaustWithGet(caller);
            }
            for (Scope scope : Scope.values()) {
                MvcResult eligible = entryWith("OPTIONS", scope, fixture.slug(scope), caller);
                MvcResult absent = entryWith("OPTIONS", scope, NO_SUCH_SLUG, caller);
                String when = (exhausted ? "上限の後" : "上限の前") + " " + scope;
                for (MvcResult r : List.of(eligible, absent)) {
                    assertThat(status(r)).as("OPTIONS %s", when).isEqualTo(200);
                    assertThat(r.getResponse().getHeader("Allow")).as("OPTIONS %s", when).isEqualTo("GET,HEAD,OPTIONS");
                    assertThat(r.getResponse().getContentAsString()).as("OPTIONS %s の本文", when).isEmpty();
                }
            }
        }
    }

    @Test
    @DisplayName("#1 対照: 小文字・大小混在のメソッド名（get・head・Head）は門前で 400（資格あり・不在で同じ、Controller に届かない）")
    void 大小文字違いのメソッドは門前で400() throws Exception {
        Long caller = newUser();
        for (String method : List.of("get", "head", "Head", "gEt")) {
            for (Scope scope : Scope.values()) {
                assertThat(status(entryWith(method, scope, fixture.slug(scope), caller)))
                        .as("%s %s 資格あり", method, scope).isEqualTo(400);
                assertThat(status(entryWith(method, scope, NO_SUCH_SLUG, caller)))
                        .as("%s %s 不在", method, scope).isEqualTo(400);
            }
        }
        assertThat(consumedByProbe(caller)).as("400 の門前拒否は枠に届かない（観測の 1 回だけ）").isEqualTo(1);
    }
}
