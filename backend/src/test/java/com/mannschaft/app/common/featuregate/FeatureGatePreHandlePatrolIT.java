package com.mannschaft.app.common.featuregate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.mvc.condition.NameValueExpression;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261012-2339 AC5: 全ハンドラ巡回 IT（試練）。
 *
 * <h2>何を固めるか</h2>
 * <p>実コンテキストの {@link RequestMappingHandlerMapping} から、ゲート宣言（{@link RequireFeature}。クラス単位・メソッド単位）
 * を持つ全 {@link HandlerMethod} を列挙し、有効キー別に設定したうえで<b>MVC の引数解決で必ず失敗する入力</b>
 * （宣言どおりの Content-Type で壊れた本文 {@code &#123;}、非数値のパス変数、必須クエリの欠落、multipart は正しい multipart 要求で
 * 必須パート欠落）で叩き、全件 403 {@code FEATURE_GATE_001} になることを確かめる。</p>
 * <ul>
 *   <li>閉鎖キーを持つハンドラ（{@link AlwaysReachable} 付きも除外しない）: 閉鎖 OFF・機能別キー ON → 403。</li>
 *   <li>機能別キーを持つハンドラ（閉鎖キーと併存するものを含む）: 閉鎖 ON・機能別キー OFF → 403。</li>
 *   <li>ゲート宣言なし: 対象外（件数と理由を記録）。</li>
 *   <li>GET 対応のハンドラは HEAD でも 403。</li>
 * </ul>
 *
 * <h2>宣言照合は新しい判定部品に頼らない</h2>
 * <p>巡回の抽出は {@link AnnotatedElementUtils} で注釈を独立に読む（新ゲートの評価部品が宣言を見落としても、巡回の母集団は減らない）。
 * 実際に選ばれた {@link HandlerMethod} が予定のメソッドと一致することも {@link MvcResult#getHandler()} で確かめる。</p>
 *
 * <h2>現行（Aspect のみ）での期待</h2>
 * <p>現行は引数解決が Aspect より先に走るため、壊れた本文・非数値 ID・必須クエリ欠落の経路は 400（slug 経路は 404）になり red。
 * 入力を壊せない経路（引数なし等）は現行でも Aspect の 403 になる。</p>
 *
 * <h2>構成キー</h2>
 * <p>{@code addFilters=false}（既存の {@code ShiftScheduleFeatureGateContractIT} 等と同じ構成キー）。前段フィルタの応答は本行の範囲外で、
 * 巡回の観点（MVC 内の順序）から外すため。認証は {@link SecurityContextHolder} に直接置く。</p>
 *
 * <h2>後始末</h2>
 * <p>巡回で切り替えたフラグ行は、試験の前の状態（行の有無と値）へ必ず戻す。閉鎖キーは全体の TestExecutionListener が各試験の前に置き直す。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261012-2339 AC5 全ハンドラ巡回（閉鎖・機能ゲートは引数解決より先）")
class FeatureGatePreHandlePatrolIT extends AbstractMySqlIntegrationTest {

    static final String INTERCEPTOR_SIMPLE_NAME = "FeatureGateHandlerInterceptor";
    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;
    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final String NON_NUMERIC = "cmp2339x";
    private static final String NUMERIC = "999999999";
    private static final long USER_ID = 926_133_901L;
    private static final Pattern VAR = Pattern.compile("\\{(\\*?)([^}:]+)(?::((?:[^{}]|\\{[^{}]*})+))?}");
    /** 他の拒否系 Interceptor（新ゲートはこれらより先）。 */
    private static final List<String> OTHER_REJECTING_INTERCEPTORS = List.of(
            "ExtendedScopeTypeInterceptor", "SupportAccessHandlerInterceptor", "TimelinePostScopeInterceptor",
            "SurveyProxyResponseAuthorizationInterceptor");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;

    private Map<String, Boolean> flagSnapshot;

    @BeforeEach
    void setUp() {
        flagSnapshot = new HashMap<>();
        jdbc.query("SELECT flag_key, is_enabled FROM feature_flags",
                rs -> {
                    flagSnapshot.put(rs.getString(1), rs.getBoolean(2));
                });
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                Long.toString(USER_ID), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_MEMBER"),
                        new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN"))));
    }

    @AfterEach
    void restoreFlags() {
        SecurityContextHolder.clearContext();
        Set<String> now = new LinkedHashSet<>(jdbc.queryForList("SELECT flag_key FROM feature_flags", String.class));
        for (String key : now) {
            if (!flagSnapshot.containsKey(key)) {
                jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", key);
            }
        }
        flagSnapshot.forEach((key, enabled) ->
                jdbc.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", enabled, key));
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // =====================================================================
    // 巡回本体
    // =====================================================================

    @Test
    @DisplayName("ゲート宣言のある全ハンドラが、引数解決で失敗する入力でも有効キー別の設定で 403 FEATURE_GATE_001（HEAD 含む・0 件通過禁止）")
    void 全ハンドラが引数解決より先に閉鎖403() throws Exception {
        List<Target> targets = new ArrayList<>();
        Map<String, Integer> excluded = new TreeMap<>();
        int enumerated = 0;
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
            enumerated++;
            Target t = Target.of(e.getKey(), e.getValue());
            if (t.keys().isEmpty()) {
                excluded.merge("ゲート宣言なし（既存契約維持）", 1, Integer::sum);
                continue;
            }
            targets.add(t);
        }
        targets.sort(Comparator.comparing(Target::label));
        Set<String> allKeys = new LinkedHashSet<>();
        targets.forEach(t -> allKeys.addAll(t.keys()));

        List<String> failures = new ArrayList<>();
        Map<String, Integer> observedCensus = new TreeMap<>();
        Map<String, Integer> inputCensus = new TreeMap<>();
        int executed = 0;
        int headExecuted = 0;
        int phase2HeadExecuted = 0;
        int alwaysReachableExecuted = 0;

        // 段 1: 閉鎖 OFF・機能別キー ON → 閉鎖キーを持つハンドラ
        Map<String, Boolean> phase1 = new LinkedHashMap<>();
        allKeys.forEach(k -> phase1.put(k, true));
        phase1.put(CLOSURE_KEY, false);
        applyFlags(phase1);
        for (Target t : targets) {
            if (!t.keys().contains(CLOSURE_KEY)) {
                continue;
            }
            executed++;
            if (t.alwaysReachable()) {
                alwaysReachableExecuted++;
            }
            inputCensus.merge(t.inputKind(), 1, Integer::sum);
            check("閉鎖OFF・機能別ON", t, t.httpMethod(), failures, observedCensus);
            if (t.supportsGet()) {
                headExecuted++;
                check("閉鎖OFF・機能別ON(HEAD)", t, HttpMethod.HEAD, failures, observedCensus);
            }
        }

        // 段 2: 閉鎖 ON・機能別キー OFF → 機能別キーを持つハンドラ（閉鎖キーと併存するものを含む）
        Map<String, Boolean> phase2 = new LinkedHashMap<>();
        allKeys.forEach(k -> phase2.put(k, false));
        phase2.put(CLOSURE_KEY, true);
        applyFlags(phase2);
        int phase2Executed = 0;
        for (Target t : targets) {
            if (t.keys().stream().noneMatch(k -> !CLOSURE_KEY.equals(k))) {
                continue;
            }
            executed++;
            phase2Executed++;
            inputCensus.merge(t.inputKind(), 1, Integer::sum);
            check("閉鎖ON・機能別OFF", t, t.httpMethod(), failures, observedCensus);
            if (t.supportsGet()) {
                headExecuted++;
                phase2HeadExecuted++;
                check("閉鎖ON・機能別OFF(HEAD)", t, HttpMethod.HEAD, failures, observedCensus);
            }
        }

        System.out.printf("[CMP-2339 巡回] 列挙 %d 本 / ゲート宣言あり %d 本 / 対象外 %s / 実行 %d 件（うち段2 %d 件、HEAD %d 件"
                        + "〔段1 %d 件・段2 %d 件〕、@AlwaysReachable %d 件）/ 入力の種類 %s / 観測 %s / 失敗 %d 件%n",
                enumerated, targets.size(), excluded, executed, phase2Executed, headExecuted,
                headExecuted - phase2HeadExecuted, phase2HeadExecuted, alwaysReachableExecuted,
                inputCensus, observedCensus, failures.size());
        List<String> structural = failures.stream()
                .filter(f -> f.contains("選ばれたハンドラが予定と違う") || f.contains("→ 例外 ")).toList();
        System.out.printf("[CMP-2339 巡回] ハンドラ不一致・例外 %d 件（入力生成の問題。ゲートの順序と無関係に赤のまま残るもの）:%n%s%n",
                structural.size(), String.join("\n", structural));
        assertThat(targets).as("ゲート宣言のあるハンドラが 0 件（列挙の誤り）").isNotEmpty();
        assertThat(executed).as("実行 0 件の通過を禁止する").isPositive();
        assertThat(phase2Executed).as("機能別キーの段が 0 件").isPositive();
        assertThat(headExecuted - phase2HeadExecuted).as("段1（閉鎖キー）の HEAD が 0 件").isPositive();
        assertThat(phase2HeadExecuted).as("段2（機能別キー）の HEAD が 0 件").isPositive();
        assertThat(failures)
                .as("引数解決より先に 403 FEATURE_GATE_001 にならないハンドラ %d 件（先頭 80 件）:%n%s", failures.size(),
                        String.join("\n", failures.subList(0, Math.min(80, failures.size()))))
                .isEmpty();
    }

    @Test
    @DisplayName("代表（現行で確実に red）: シフト表の作成に壊れた JSON を閉鎖 OFF で送ると 403 FEATURE_GATE_001（引数解決の 400 より先）")
    void 代表_壊れた本文でも閉鎖403() throws Exception {
        applyFlags(Map.of(CLOSURE_KEY, false, "FEATURE_SHIFT_ENABLED", true));

        MvcResult result = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/shifts/schedules")
                        .param("teamId", "1").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andReturn();

        assertThat(result.getResponse().getStatus())
                .as("本文: %s", result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(errorCode(result)).isEqualTo(GATE_CODE);
    }

    // =====================================================================
    // 登録順序（経路別）
    // =====================================================================

    @Test
    @DisplayName("/api/** の登録済み HandlerExecutionChain: 表示版 Interceptor → 新ゲート → 他の拒否系 Interceptor の順")
    void api配下の登録順序() throws Exception {
        List<String> names = interceptorNames("GET", "/api/v1/shifts/schedules/1");

        int view = names.indexOf("ExtendedScopeViewInterceptor");
        int gate = names.indexOf(INTERCEPTOR_SIMPLE_NAME);
        assertThat(view).as("表示版 Interceptor が登録されている: %s", names).isGreaterThanOrEqualTo(0);
        assertThat(gate).as("新ゲート %s が /api/** の chain に登録されている: %s", INTERCEPTOR_SIMPLE_NAME, names)
                .isGreaterThanOrEqualTo(0);
        assertThat(gate).as("新ゲートは表示版の直後: %s", names).isEqualTo(view + 1);
        for (String other : OTHER_REJECTING_INTERCEPTORS) {
            int idx = names.indexOf(other);
            if (idx >= 0) {
                assertThat(gate).as("新ゲートは %s より先: %s", other, names).isLessThan(idx);
            }
        }
        assertThat(names).as("前提: 他の拒否系 Interceptor が少なくとも1つ chain にある: %s", names)
                .containsAnyElementsOf(OTHER_REJECTING_INTERCEPTORS);
    }

    @Test
    @DisplayName("/api 外（/billing/**）でも新ゲートが chain に存在し、適用される他の拒否系 Interceptor より先")
    void api外の登録順序() throws Exception {
        HandlerExecutionChain chain = chain("GET", "/billing/checkout/success");
        assertThat(chain.getHandler()).as("前提: /billing はハンドラ（BillingReturnController）に解決される")
                .isInstanceOf(HandlerMethod.class);
        assertThat(((HandlerMethod) chain.getHandler()).getBeanType().getSimpleName()).isEqualTo("BillingReturnController");
        List<String> names = names(chain);

        int gate = names.indexOf(INTERCEPTOR_SIMPLE_NAME);
        assertThat(gate).as("新ゲート %s が /billing の chain に登録されている（全パス登録）: %s", INTERCEPTOR_SIMPLE_NAME, names)
                .isGreaterThanOrEqualTo(0);
        for (String other : OTHER_REJECTING_INTERCEPTORS) {
            int idx = names.indexOf(other);
            if (idx >= 0) {
                assertThat(gate).as("新ゲートは %s より先: %s", other, names).isLessThan(idx);
            }
        }
    }

    @Test
    @DisplayName("/billing の実在経路（@AlwaysReachable・閉鎖キー）を閉鎖 OFF で叩くと 403 FEATURE_GATE_001（/api 外も対象）")
    void billingも閉鎖403() throws Exception {
        applyFlags(Map.of(CLOSURE_KEY, false));

        MvcResult result = mockMvc.perform(MockMvcRequestBuilders.get("/billing/checkout/success")
                .param("state", "cmp2339-invalid-state")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(result)).isEqualTo(GATE_CODE);
    }

    // =====================================================================
    // helper
    // =====================================================================

    private void check(String phase, Target t, HttpMethod method, List<String> failures,
                       Map<String, Integer> observedCensus) {
        String label = phase + "\t" + method + " " + t.url() + "\t" + t.label() + "\t入力=" + t.inputKind();
        try {
            MvcResult result = mockMvc.perform(t.request(method)).andReturn();
            int status = result.getResponse().getStatus();
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            String code = HttpMethod.HEAD.equals(method) ? "(HEAD)" : errorCode(body);
            observedCensus.merge(status + " " + code, 1, Integer::sum);
            Object handler = result.getHandler();
            if (!(handler instanceof HandlerMethod hm) || !hm.getMethod().equals(t.handler().getMethod())) {
                failures.add(label + "\t選ばれたハンドラが予定と違う: " + describe(handler) + " status=" + status);
                return;
            }
            boolean ok = status == 403 && (HttpMethod.HEAD.equals(method) || GATE_CODE.equals(code));
            if (!ok) {
                failures.add(label + "\t→ " + status + " " + code + " " + abbreviate(body));
                return;
            }
            if (HttpMethod.HEAD.equals(method)) {
                checkHeadContract(label, t, result, failures);
            }
        } catch (Exception ex) {
            observedCensus.merge("例外", 1, Integer::sum);
            failures.add(label + "\t→ 例外 " + ex.getClass().getSimpleName() + ": " + abbreviate(String.valueOf(ex.getMessage())));
        }
    }

    /**
     * HEAD のヘッダー契約: 同じ要求を GET で送ったときの 403 {@code FEATURE_GATE_001} と、Content-Type・Cache-Control・
     * 表示版ヘッダー（有無と値）が一致すること（改訂第2版。本文の内容は比較しない）。
     * HEAD の本文を捨てるのはコンテナ（Tomcat）の役目で MockMvc では捨てられないため、本文が空であることは
     * 実 Tomcat の {@code FeatureGateHeadTomcatIT} で確かめる。
     */
    private void checkHeadContract(String label, Target t, MvcResult head, List<String> failures) throws Exception {
        MvcResult get = mockMvc.perform(t.request(HttpMethod.GET)).andReturn();
        int getStatus = get.getResponse().getStatus();
        String getCode = errorCode(get);
        if (getStatus != 403 || !GATE_CODE.equals(getCode)) {
            failures.add(label + "\tHEAD の比較基準（同じ要求の GET）が 403 " + GATE_CODE + " でない: " + getStatus + " " + getCode);
            return;
        }
        List<String> diffs = new ArrayList<>();
        for (String name : List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.CACHE_CONTROL, ExtendedScopeView.HEADER_NAME)) {
            String h = head.getResponse().getHeader(name);
            String g = get.getResponse().getHeader(name);
            if (!java.util.Objects.equals(h, g)) {
                diffs.add(name + " HEAD=" + h + " GET=" + g);
            }
        }
        if (!diffs.isEmpty()) {
            failures.add(label + "\tHEAD のヘッダー契約が GET の 403 と違う: " + String.join(", ", diffs));
        }
    }

    private void applyFlags(Map<String, Boolean> flags) {
        flags.forEach((key, enabled) -> {
            FeatureFlagEntity entity = featureFlagRepository.findByFlagKey(key)
                    .orElseGet(() -> FeatureFlagEntity.builder().flagKey(key)
                            .description("CMP-261012-2339 巡回試験用").build());
            entity.updateFlag(enabled, null);
            featureFlagRepository.save(entity);
        });
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private HandlerExecutionChain chain(String method, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        ServletRequestPathUtils.parseAndCache(request);
        HandlerExecutionChain chain = handlerMapping.getHandler(request);
        assertThat(chain).as("%s %s のハンドラが引ける", method, path).isNotNull();
        return chain;
    }

    private List<String> interceptorNames(String method, String path) throws Exception {
        return names(chain(method, path));
    }

    private static List<String> names(HandlerExecutionChain chain) {
        List<String> names = new ArrayList<>();
        for (HandlerInterceptor i : chain.getInterceptorList()) {
            names.add(ClassUtils.getUserClass(i).getSimpleName());
        }
        return names;
    }

    private String errorCode(MvcResult result) throws Exception {
        return errorCode(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String errorCode(String body) {
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode code = node == null ? null : node.at("/error/code");
            return code == null || code.isMissingNode() ? "(コードなし)" : code.asText();
        } catch (Exception e) {
            return "(JSONでない)";
        }
    }

    private static String describe(Object handler) {
        if (handler instanceof HandlerMethod hm) {
            return hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName();
        }
        return String.valueOf(handler);
    }

    private static String abbreviate(String s) {
        String oneLine = s.replaceAll("\\s+", " ");
        return oneLine.length() <= 160 ? oneLine : oneLine.substring(0, 160) + "…";
    }

    /** 巡回の1ハンドラ（宣言は注釈を独立に読む）。 */
    record Target(RequestMappingInfo info, HandlerMethod handler, Set<String> keys, boolean alwaysReachable,
                  String url, HttpMethod httpMethod, String contentType, boolean hasBody, boolean multipart,
                  Map<String, String> params, Map<String, String> headers, String label, String inputKind) {

        static Target of(RequestMappingInfo info, HandlerMethod handler) {
            Class<?> userClass = ClassUtils.getUserClass(handler.getBeanType());
            Set<String> keys = new LinkedHashSet<>();
            RequireFeature methodLevel = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), RequireFeature.class);
            if (methodLevel != null) {
                keys.addAll(Arrays.asList(methodLevel.value()));
            }
            RequireFeature classLevel = AnnotatedElementUtils.findMergedAnnotation(userClass, RequireFeature.class);
            if (classLevel != null) {
                keys.addAll(Arrays.asList(classLevel.value()));
            }
            boolean alwaysReachable = AnnotatedElementUtils.hasAnnotation(handler.getMethod(), AlwaysReachable.class);

            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            HttpMethod httpMethod = methods.isEmpty() ? HttpMethod.GET
                    : HttpMethod.valueOf(methods.stream().sorted().findFirst().orElseThrow().name());
            String pattern = info.getPatternValues().stream().sorted().findFirst().orElse("/");
            List<String> kinds = new ArrayList<>();
            String url = fillPattern(pattern, kinds);

            Set<MediaType> consumes = info.getConsumesCondition().getConsumableMediaTypes();
            MediaType consumed = consumes.stream().filter(m -> !m.isWildcardType() && !m.isWildcardSubtype())
                    .findFirst().orElse(MediaType.APPLICATION_JSON);
            boolean multipart = MediaType.MULTIPART_FORM_DATA.isCompatibleWith(consumed)
                    && !consumes.isEmpty();
            boolean hasBody = false;
            boolean requiredQuery = false;
            for (MethodParameter p : handler.getMethodParameters()) {
                if (p.hasParameterAnnotation(RequestBody.class)) {
                    hasBody = true;
                }
                org.springframework.web.bind.annotation.RequestParam rp =
                        p.getParameterAnnotation(org.springframework.web.bind.annotation.RequestParam.class);
                if (rp != null && rp.required()
                        && org.springframework.web.bind.annotation.ValueConstants.DEFAULT_NONE.equals(rp.defaultValue())
                        && p.getParameterType() != java.util.Optional.class) {
                    requiredQuery = true;
                }
            }
            if (multipart) {
                kinds.add("multipart(必須パート欠落)");
            } else if (hasBody) {
                kinds.add("壊れた本文");
            }
            if (requiredQuery) {
                kinds.add("必須クエリ欠落");
            }
            Map<String, String> params = new LinkedHashMap<>();
            for (NameValueExpression<String> expr : info.getParamsCondition().getExpressions()) {
                if (!expr.isNegated()) {
                    params.put(expr.getName(), expr.getValue() != null ? expr.getValue() : NON_NUMERIC);
                }
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (NameValueExpression<String> expr : info.getHeadersCondition().getExpressions()) {
                if (!expr.isNegated()) {
                    headers.put(expr.getName(), expr.getValue() != null ? expr.getValue() : NON_NUMERIC);
                }
            }
            String inputKind = kinds.isEmpty() ? "壊せる入力なし" : String.join("+", kinds);
            String label = userClass.getSimpleName() + "#" + handler.getMethod().getName();
            return new Target(info, handler, keys, alwaysReachable, url, httpMethod,
                    consumes.isEmpty() ? null : consumed.toString(), hasBody, multipart, params, headers,
                    label, inputKind);
        }

        boolean supportsGet() {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            return methods.isEmpty() || methods.contains(RequestMethod.GET);
        }

        MockHttpServletRequestBuilder request(HttpMethod method) {
            MockHttpServletRequestBuilder builder;
            if (multipart && !HttpMethod.HEAD.equals(method)) {
                MockMultipartHttpServletRequestBuilder mp = MockMvcRequestBuilders.multipart(method, url);
                mp.file(new MockMultipartFile("cmp2339-dummy", "cmp2339.txt", "text/plain",
                        "cmp2339".getBytes(StandardCharsets.UTF_8)));
                builder = mp;
            } else {
                builder = MockMvcRequestBuilders.request(method, url);
                if (hasBody && !HttpMethod.HEAD.equals(method)) {
                    builder.contentType(contentType != null ? contentType : MediaType.APPLICATION_JSON_VALUE).content("{");
                } else if (contentType != null && !HttpMethod.HEAD.equals(method)) {
                    builder.contentType(contentType);
                }
            }
            params.forEach(builder::param);
            headers.forEach(builder::header);
            return builder;
        }

        private static String fillPattern(String pattern, List<String> kinds) {
            Matcher m = VAR.matcher(pattern);
            StringBuilder out = new StringBuilder();
            boolean nonNumeric = false;
            while (m.find()) {
                String regex = m.group(3);
                String value;
                if (regex == null || NON_NUMERIC.matches(regex)) {
                    value = NON_NUMERIC;
                    nonNumeric = true;
                } else if (NUMERIC.matches(regex)) {
                    value = NUMERIC;
                } else {
                    value = NON_NUMERIC;
                    nonNumeric = true;
                }
                m.appendReplacement(out, Matcher.quoteReplacement(value));
            }
            m.appendTail(out);
            if (nonNumeric) {
                kinds.add("非数値パス変数");
            }
            return out.toString();
        }
    }
}
