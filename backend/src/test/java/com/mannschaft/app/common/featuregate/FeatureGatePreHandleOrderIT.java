package com.mannschaft.app.common.featuregate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.SharedRepositoryProxy;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.validation.ConstraintViolationException;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.NameMatchMethodPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261012-2339 AC4・AC6・AC7・AC10・ハンドラ決定前の不一致（405・406・415）の試練（フィルタ有効の実コンテキスト）。
 *
 * <h2>現行（Aspect のみ）での期待</h2>
 * <ul>
 *   <li>red（新ゲートで直る）: 閉鎖中の不正本文・不在 slug（Converter の 404 COMMON_005 と slug 解決 Service の呼び出し）・
 *       MVC 標準のメソッド検証（{@link HandlerMethodValidationException}）・Loyalty の 4,096 バイト境界の壊れた本文・
 *       ハンドラ決定後の Content-Type 不一致。</li>
 *   <li>green（現契約の固定）: 閉鎖 ON の対照、前段フィルタ（Loyalty 4,097 バイト）・Security（401・URL 認可）・CORS preflight・
 *       ハンドラ決定前の 405・406・415（実測値）、ON の評価回数の記録。</li>
 * </ul>
 *
 * <h2>構成キー</h2>
 * <p>override を置かず基底の共有コンテキスト（フィルタ有効）に乗る。閉鎖 OFF は {@link ExtendedScopeClosed} 札で表す。</p>
 */
@DisplayName("CMP-261012-2339 閉鎖ゲートと MVC 引数解決・前段の順序（AC4・AC6・AC7・AC10・405/406/415）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class FeatureGatePreHandleOrderIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final long USER_ID = 926_133_911L;
    private static final String NO_SUCH_SLUG = "cmp2339-no-such-team-slug";
    private static final String ORIGIN = "http://localhost:3000";

    private static Long teamId;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TeamService teamService;
    @Autowired
    private FeatureFlagService featureFlagService;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void ensureFixture() {
        if (teamId != null) {
            return;
        }
        teamId = new TransactionTemplate(transactionManager).execute(tx -> {
            MembershipTestHelper.insertActiveUser(em, USER_ID);
            return TeamOrgFixtureHelper.insertTeam(em, "CMP2339 順序 チーム",
                    "cmp2339-order-" + UUID.randomUUID().toString().substring(0, 8));
        });
    }

    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        if (teamId == null) {
            return;
        }
        Long team = teamId;
        teamId = null;
        jdbc.update("DELETE FROM teams WHERE id = ?", team);
        jdbc.update("DELETE FROM users WHERE id = ?", USER_ID);
    }

    private static RequestPostProcessor authed() {
        return user(Long.toString(USER_ID)).roles("USER");
    }

    // =====================================================================
    // AC4: クラス単位の閉鎖キー・slug・@Validated・MVC 標準のメソッド検証
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC4 クラス単位の閉鎖キーの Controller（駐車場）に壊れた JSON を閉鎖中に送ると 403 FEATURE_GATE_001")
    void クラス単位閉鎖キーのControllerは不正本文でも403() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/teams/{teamId}/parking/spaces", teamId).with(authed())
                .contentType(MediaType.APPLICATION_JSON).content("{")).andReturn();

        assertGate(result);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC4・AC6 不在 slug を閉鎖中に送ると 403 FEATURE_GATE_001（Converter の 404 COMMON_005 にならない）で、slug 解決 Service を呼ばない")
    void 不在slugは閉鎖中403でslug解決Serviceを呼ばない() throws Exception {
        AtomicInteger resolveCalls = new AtomicInteger();
        MvcResult result = probe(teamService, "resolveTeamId", resolveCalls,
                () -> mockMvc.perform(get("/api/v1/teams/{teamId}/parking/spaces", NO_SUCH_SLUG).with(authed())).andReturn());

        assertGate(result);
        assertThat(resolveCalls.get()).as("TeamService#resolveTeamId（slug 解決）の呼び出し回数").isZero();
    }

    @Test
    @DisplayName("AC4 対照: 閉鎖 ON なら不在 slug は現行どおり 404 COMMON_005 で、slug 解決 Service を通る")
    void 不在slugは閉鎖ONなら現行の404() throws Exception {
        AtomicInteger resolveCalls = new AtomicInteger();
        MvcResult result = probe(teamService, "resolveTeamId", resolveCalls,
                () -> mockMvc.perform(get("/api/v1/teams/{teamId}/parking/spaces", NO_SUCH_SLUG).with(authed())).andReturn());

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("404 COMMON_005");
        assertThat(resolveCalls.get()).as("前提: この経路は slug を TeamService#resolveTeamId で解決する").isPositive();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC4 クラス単位 @Validated の Controller（求人）に @Min 違反を閉鎖中に送ると 403 FEATURE_GATE_001")
    void Validatedクラスの制約違反は閉鎖中403() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/jobs/fee-preview").param("baseRewardJpy", "-1").with(authed()))
                .andReturn();

        assertGate(result);
    }

    @Test
    @DisplayName("AC4 対照: 閉鎖 ON ならクラス単位 @Validated の @Min 違反は現行どおり 400（ConstraintViolationException 経路）")
    void Validatedクラスの制約違反は閉鎖ONなら400() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/jobs/fee-preview").param("baseRewardJpy", "-1").with(authed()))
                .andReturn();

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo(VALIDATED_CLASS_CONTRACT);
        assertThat(result.getResolvedException()).isInstanceOf(ConstraintViolationException.class);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC4 MVC 標準のメソッド検証: GET /api/v1/loyalty/accounts/me?limit=0 は閉鎖中 403 FEATURE_GATE_001")
    void MVC標準のメソッド検証は閉鎖中403() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/loyalty/accounts/me").param("limit", "0").with(authed()))
                .andReturn();

        assertGate(result);
    }

    @Test
    @DisplayName("AC4 対照: 閉鎖 ON なら limit=0 は 400 COMMON_001 で、解決された例外は HandlerMethodValidationException")
    void MVC標準のメソッド検証は閉鎖ONなら400() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/loyalty/accounts/me").param("limit", "0").with(authed()))
                .andReturn();

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("400 COMMON_001");
        assertThat(result.getResolvedException()).isInstanceOf(HandlerMethodValidationException.class);
    }

    // =====================================================================
    // AC7: 前段フィルタ・認証・URL 認可・CORS の順序維持
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC7 Loyalty の閉鎖中・認証済み: 4,096 バイトの壊れた本文は 403 FEATURE_GATE_001（前段を通り、MVC 内で閉鎖が先）")
    void Loyalty4096バイトは閉鎖403() throws Exception {
        MvcResult result = mockMvc.perform(loyaltyPost(4096).with(authed())).andReturn();

        assertGate(result);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC7 Loyalty の閉鎖中・認証済み: 4,097 バイトは前段フィルタの 400 COMMON_001 のまま（MVC に到達しない）")
    void Loyalty4097バイトは前段の400() throws Exception {
        MvcResult result = mockMvc.perform(loyaltyPost(4097).with(authed())).andReturn();

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("400 COMMON_001");
        assertThat(result.getHandler()).as("前段フィルタで終わり、ハンドラは選ばれない").isNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC7 Loyalty の閉鎖中・未認証: 4,097 バイト・4,096 バイトとも現行の応答（Security が先）のまま")
    void Loyalty未認証は現行応答() throws Exception {
        MvcResult over = mockMvc.perform(loyaltyPost(4097)).andReturn();
        MvcResult under = mockMvc.perform(loyaltyPost(4096)).andReturn();

        assertThat(statusAndCode(over)).as(body(over)).isEqualTo(UNAUTH_LOYALTY_CONTRACT);
        assertThat(statusAndCode(under)).as(body(under)).isEqualTo(UNAUTH_LOYALTY_CONTRACT);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC7 URL 認可は閉鎖より先のまま: 未認証の業務 API は 401、SYSTEM_ADMIN 予約の API に一般利用者は URL 認可の 403")
    void URL認可は閉鎖より先() throws Exception {
        MvcResult unauth = mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", "abc")).andReturn();
        MvcResult notAdmin = mockMvc.perform(get("/api/v1/system-admin/reports").with(authed())).andReturn();

        assertThat(statusAndCode(unauth)).as(body(unauth)).isEqualTo(UNAUTH_CONTRACT);
        assertThat(statusAndCode(notAdmin)).as(body(notAdmin)).isEqualTo(URL_AUTHZ_CONTRACT);
        assertThat(unauth.getHandler()).as("401 は Security で終わり MVC に届かない").isNull();
        assertThat(notAdmin.getHandler()).as("URL 認可の 403 は Security で終わり MVC に届かない").isNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC7 CORS preflight（OPTIONS）は閉鎖中もフィルタで許可され、CORS ヘッダーが付く")
    void CORSpreflightは閉鎖中も許可() throws Exception {
        MvcResult result = mockMvc.perform(options("/api/v1/shifts/schedules")
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type")).andReturn();

        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ORIGIN);
    }

    // =====================================================================
    // 改訂第2版: ハンドラ決定前の不一致（405・406・415）は対象外。実測して固定する
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("405: 対応しない HTTP メソッド（PUT シフト表詳細）は閉鎖中も現行の応答で、ハンドラは選ばれない")
    void 未対応メソッドは現行の405() throws Exception {
        MvcResult result = mockMvc.perform(put("/api/v1/shifts/schedules/{id}", 1L).with(authed())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();

        assertThat(statusAndCode(result)).as("%s / %s", body(result), result.getResolvedException())
                .isEqualTo(METHOD_NOT_ALLOWED_CONTRACT);
        assertThat(result.getResolvedException()).isInstanceOf(METHOD_NOT_ALLOWED_EXCEPTION);
        assertThat(result.getHandler()).as("ハンドラ決定前の不一致").isNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("406: produces=PDF の経路（シフト PDF）に Accept: application/json は閉鎖中も現行の応答で、ハンドラは選ばれない")
    void 内容交渉の不一致は現行の406() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/shifts/schedules/{id}/pdf", 1L).with(authed())
                .accept(MediaType.APPLICATION_JSON)).andReturn();

        assertThat(statusAndCode(result)).as("%s / %s", body(result), result.getResolvedException())
                .isEqualTo(NOT_ACCEPTABLE_CONTRACT);
        assertThat(result.getResolvedException()).isInstanceOf(NOT_ACCEPTABLE_EXCEPTION);
        assertThat(result.getHandler()).as("ハンドラ決定前の不一致").isNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("415: consumes=multipart の経路（職務経歴書の写真）に JSON は閉鎖中も現行の応答で、ハンドラは選ばれない")
    void consumes不一致は現行の415() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/resumes/{id}/photo", 1L).with(authed())
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();

        assertThat(statusAndCode(result)).as("%s / %s", body(result), result.getResolvedException())
                .isEqualTo(UNSUPPORTED_MEDIA_TYPE_CONTRACT);
        assertThat(result.getResolvedException()).isInstanceOf(UNSUPPORTED_MEDIA_TYPE_EXCEPTION);
        assertThat(result.getHandler()).as("ハンドラ決定前の不一致").isNull();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("ハンドラ決定後の本文読み取り失敗（consumes 未宣言の経路に text/plain）は新ゲートの後: 閉鎖中は 403 FEATURE_GATE_001")
    void ハンドラ決定後のメディアタイプ失敗は閉鎖403() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/shifts/schedules").param("teamId", "1").with(authed())
                .contentType(MediaType.TEXT_PLAIN).content("cmp2339")).andReturn();

        assertThat(result.getHandler()).as("consumes 未宣言なのでハンドラは決まる").isInstanceOf(HandlerMethod.class);
        assertGate(result);
    }

    // =====================================================================
    // AC10: ON の代表経路の評価回数と DB 参照数（記録）
    // =====================================================================

    @Test
    @DisplayName("AC10 ON の代表経路（閉鎖キーのみ・閉鎖＋機能別キー）で、フラグ評価回数と DB 参照数を測って記録する")
    void ONの評価回数とDB参照数を記録する() throws Exception {
        // 共有 DB のシフトキーを試験前の状態（行の有無と値）へ戻す（巡回 IT の後始末と同じ方式。閉鎖キーは全体の Listener が置き直す）
        String shiftKey = "FEATURE_SHIFT_ENABLED";
        List<Boolean> before = jdbc.query("SELECT is_enabled FROM feature_flags WHERE flag_key = ?",
                (rs, i) -> rs.getBoolean(1), shiftKey);
        try {
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, shiftKey);
            measureEvaluations();
        } finally {
            if (before.isEmpty()) {
                jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", shiftKey);
            } else {
                jdbc.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", before.get(0), shiftKey);
            }
            FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        }
    }

    private void measureEvaluations() throws Exception {
        String[][] cases = {
                {"閉鎖キーのみ", "/api/v1/jobs/fee-preview?baseRewardJpy=100"},
                {"閉鎖＋機能別", "/api/v1/shifts/schedules?teamId=" + teamId},
        };
        for (String[] c : cases) {
            for (String cache : new String[]{"キャッシュ空", "キャッシュ温"}) {
                if ("キャッシュ空".equals(cache)) {
                    FeatureFlagTestSupport.clearFlagCaches(cacheManager);
                }
                AtomicInteger evaluations = new AtomicInteger();
                AtomicInteger dbReads = new AtomicInteger();
                MvcResult result = probe(featureFlagService, "isEnabled", evaluations,
                        () -> probe(SharedRepositoryProxy.of(applicationContext, FeatureFlagRepository.class), "findByFlagKey", dbReads,
                                () -> mockMvc.perform(get(c[1]).with(authed())).andReturn()));
                System.out.printf("[CMP-2339 二重評価] %s %s: status=%d isEnabled=%d回 findByFlagKey=%d回%n",
                        c[0], cache, result.getResponse().getStatus(), evaluations.get(), dbReads.get());
                assertThat(statusAndCode(result)).as("ゲートに拒否されない: %s", body(result))
                        .doesNotContain(GATE_CODE);
                assertThat(evaluations.get()).as("評価が 1 回以上観測できる（記録の前提）").isPositive();
            }
        }
    }

    // =====================================================================
    // 実測値（試練で採取した現行の契約）
    // =====================================================================

    private static final String VALIDATED_CLASS_CONTRACT = "400 COMMON_001";
    private static final String UNAUTH_LOYALTY_CONTRACT = "401 (本文なし)";
    private static final String UNAUTH_CONTRACT = "401 (本文なし)";
    private static final String URL_AUTHZ_CONTRACT = "403 COMMON_002";
    private static final String METHOD_NOT_ALLOWED_CONTRACT = "405 COMMON_004";
    private static final String NOT_ACCEPTABLE_CONTRACT = "500 COMMON_999";
    private static final String UNSUPPORTED_MEDIA_TYPE_CONTRACT = "500 COMMON_999";
    private static final Class<?> METHOD_NOT_ALLOWED_EXCEPTION =
            org.springframework.web.HttpRequestMethodNotSupportedException.class;
    private static final Class<?> NOT_ACCEPTABLE_EXCEPTION = org.springframework.web.HttpMediaTypeNotAcceptableException.class;
    private static final Class<?> UNSUPPORTED_MEDIA_TYPE_EXCEPTION =
            org.springframework.web.HttpMediaTypeNotSupportedException.class;

    // =====================================================================
    // helper
    // =====================================================================

    private MockHttpServletRequestBuilder loyaltyPost(int bytes) {
        byte[] body = ("{" + " ".repeat(bytes - 1)).getBytes(StandardCharsets.UTF_8);
        assertThat(body).hasSize(bytes);
        return post("/api/v1/teams/{teamId}/loyalty/rules", teamId).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private interface Call<T> {
        T run() throws Exception;
    }

    /** proxy（Advised）の Bean に一時的に advisor を足し、指定メソッドの呼び出しを数える（構成キーを増やさない）。 */
    private static <T> T probe(Object bean, String methodName, AtomicInteger counter, Call<T> call) throws Exception {
        assertThat(bean).as("前提: %s は AOP proxy", bean.getClass()).isInstanceOf(Advised.class);
        Advised advised = (Advised) bean;
        NameMatchMethodPointcutAdvisor advisor = new NameMatchMethodPointcutAdvisor((MethodInterceptor) inv -> {
            counter.incrementAndGet();
            return inv.proceed();
        });
        advisor.setMappedName(methodName);
        advised.addAdvisor(0, advisor);
        try {
            return call.run();
        } finally {
            advised.removeAdvisor(advisor);
        }
    }

    private void assertGate(MvcResult result) throws Exception {
        assertThat(statusAndCode(result)).as("閉鎖中は引数解決より先に 403 FEATURE_GATE_001: %s", body(result))
                .isEqualTo("403 " + GATE_CODE);
    }

    private String statusAndCode(MvcResult result) throws Exception {
        String raw = body(result);
        String code;
        if (raw.isBlank()) {
            code = "(本文なし)";
        } else {
            try {
                JsonNode node = objectMapper.readTree(raw).at("/error/code");
                code = node.isMissingNode() ? "(コードなし)" : node.asText();
            } catch (Exception e) {
                code = "(JSONでない)";
            }
        }
        return result.getResponse().getStatus() + " " + code;
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
