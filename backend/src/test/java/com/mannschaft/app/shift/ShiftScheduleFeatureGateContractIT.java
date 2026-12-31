package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.service.ShiftScheduleService;
import com.mannschaft.app.shift.controller.ShiftScheduleController;
import com.mannschaft.app.shift.service.ShiftScheduleFacade;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.context.PayloadApplicationEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.SharedRepositoryProxy;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2151: シフト機能フラグ（FEATURE_SHIFT_ENABLED）OFF のとき、
 * {@code ShiftScheduleController} の全9経路が FEATURE_GATE_001 で拒否されることを固定する。
 *
 * <p>ステータスコードだけでは認可拒否と区別できないため、エラーコードまで断言する。
 * 「無効」は行が無いことの fail-close に頼らず、{@code is_enabled=false} の行を明示的に置く。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@RecordApplicationEvents
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("シフト表コントローラの機能フラグ停止契約テスト")
class ShiftScheduleFeatureGateContractIT extends AbstractMySqlIntegrationTest {

    private static final String FLAG = "FEATURE_SHIFT_ENABLED";
    private static final String GATE_CODE = "FEATURE_GATE_001";
    /** 正常な本文（OFF の「正常入力」基準と ON の 2xx 対照に使う）。CMP-261012-2339 以降はゲートが preHandle で先に効くため、不正本文でも OFF なら 403。 */
    private static final String CREATE_BODY =
            "{\"title\":\"t\",\"periodType\":\"WEEKLY\",\"startDate\":\"2026-04-01\",\"endDate\":\"2026-04-07\"}";
    private static final String BASE = "/api/v1/shifts/schedules";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ShiftScheduleService scheduleService;
    @PersistenceContext
    private EntityManager em;
    @Autowired
    private ShiftScheduleController scheduleController;
    @Autowired
    private ShiftScheduleFacade scheduleFacade;
    @Autowired
    private ScopeLifecycleLockService scopeLifecycleLockService;
    @Autowired
    private ApplicationEvents applicationEvents;

    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long teamId;
    private Long adminId;
    private Long scheduleId;
    private boolean committedFixture;
    /** 試験前の FEATURE_SHIFT_ENABLED 行（null は行なし）。試験 TX の外で commit する試験の後始末で戻す。 */
    private Boolean shiftFlagBefore;
    private boolean shiftFlagRowExisted;

    @BeforeEach
    void setUp() {
        // CMP-2339: フラグ ON の 2xx 対照（cmp2339_フラグONなら11経路が正常入力で2xx）だけは試験 TX の外で走り、認可が別接続で
        // 読む fixture を commit する必要がある。試験 TX がある既存の試験では REQUIRED で同じ TX に参加し、従来と同じく rollback される。
        committedFixture = !TransactionSynchronizationManager.isActualTransactionActive();
        List<Boolean> before = jdbcTemplate.query("SELECT is_enabled FROM feature_flags WHERE flag_key = ?",
                (rs, i) -> rs.getBoolean(1), FLAG);
        shiftFlagRowExisted = !before.isEmpty();
        shiftFlagBefore = shiftFlagRowExisted ? before.get(0) : null;
        transactionTemplate.executeWithoutResult(tx -> insertFixture());

        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    private void insertFixture() {
        teamId = insertTeam("CMP2151 シフト停止 チーム");
        adminId = insertUser("cmp2151-shift-gate-admin@example.com");
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);

        scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("CMP2151 停止検証")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                .status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(LocalDateTime.of(2026, 2, 20, 10, 0))
                .createdBy(adminId)
                .build()).getId();
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        SecurityContextHolder.clearContext();
        if (committedFixture) {
            cleanupCommittedFixture();
            restoreShiftFlag();
        }
    }

    /**
     * FEATURE_SHIFT_ENABLED を試験前の状態（行の有無と値）へ戻す（巡回 IT の後始末と同じ方式）。閉鎖キーは全体の
     * TestExecutionListener が置き直すが、シフトキーは置き直されないため、試験 TX の外で commit した試験で必ず戻す。
     */
    private void restoreShiftFlag() {
        if (shiftFlagRowExisted) {
            jdbcTemplate.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", shiftFlagBefore, FLAG);
        } else {
            jdbcTemplate.update("DELETE FROM feature_flags WHERE flag_key = ?", FLAG);
        }
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @Test
    @DisplayName("フラグOFFのとき9経路すべてが FEATURE_GATE_001 で拒否される")
    void フラグOFFで全9経路が拒否される() throws Exception {
        disableFlag();

        List<MockHttpServletRequestBuilder> requests = List.of(
                get(BASE).param("teamId", teamId.toString()),
                get(BASE + "/{id}", scheduleId),
                post(BASE).param("teamId", teamId.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_BODY),
                patch(BASE + "/{id}", scheduleId)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"),
                delete(BASE + "/{id}", scheduleId),
                post(BASE + "/{id}/transition", scheduleId).param("status", "PUBLISHED"),
                get(BASE + "/{id}/summary", scheduleId),
                post(BASE + "/{id}/remind", scheduleId),
                post(BASE + "/{id}/duplicate", scheduleId));
        assertThat(requests).hasSize(9);

        for (MockHttpServletRequestBuilder request : requests) {
            mockMvc.perform(request)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value(GATE_CODE));
        }
    }

    @Test
    @DisplayName("フラグONのとき一覧はゲートに拒否されない（対照）")
    void フラグONなら通る() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);

        mockMvc.perform(get(BASE).param("teamId", teamId.toString()))
                .andExpect(status().isOk());
    }

    // =====================================================================
    // CMP-261012-2339 AC2・AC3・AC6（試練）: 引数解決より先に閉鎖・機能ゲートを評価する
    //
    // 現行（Aspect のみ）は MVC の引数解決（@Valid 本文・JSON 読取・型変換・必須クエリ）が Aspect より先に確定するため、
    // シフトキー OFF でも不正入力は 400 COMMON_001 になる（docs/evidence/CMP-260909-2151.md:19 の「既知」）。
    // 不正入力 OFF の試験は現行で red、正常入力 OFF・フラグ ON の対照は現行で green（現契約の固定）。
    // =====================================================================

    private static final String TITLE_201 = "t".repeat(201);
    private static final String UPDATE_BODY = "{\"title\":\"CMP2339 更新\"}";

    /** 経路と、その経路でゲートまで届く正常な要求（シフトキー OFF の基準応答を取る）。 */
    private record Route(String name, java.util.function.Supplier<MockHttpServletRequestBuilder> valid) {
    }

    /** 経路の不正入力（MVC の引数解決で失敗する入力）。 */
    private record BadInput(String route, String kind, java.util.function.Supplier<MockHttpServletRequestBuilder> request) {
    }

    private List<Route> routes() {
        return List.of(
                new Route("GET 一覧", () -> get(BASE).param("teamId", teamId.toString())),
                new Route("GET 詳細", () -> get(BASE + "/{id}", scheduleId)),
                new Route("POST 作成", () -> post(BASE).param("teamId", teamId.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(CREATE_BODY)),
                new Route("PATCH 更新", () -> patch(BASE + "/{id}", scheduleId)
                        .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY)),
                new Route("DELETE 削除", () -> delete(BASE + "/{id}", scheduleId)),
                new Route("POST transition", () -> post(BASE + "/{id}/transition", scheduleId).param("status", "ADJUSTING")),
                new Route("POST unarchive", () -> post(BASE + "/{id}/unarchive", scheduleId)),
                new Route("GET status-impact", () -> get(BASE + "/{id}/status-impact", scheduleId).param("action", "ARCHIVE")),
                new Route("GET summary", () -> get(BASE + "/{id}/summary", scheduleId)),
                new Route("POST remind", () -> post(BASE + "/{id}/remind", scheduleId)),
                new Route("POST duplicate", () -> post(BASE + "/{id}/duplicate", scheduleId)));
    }

    /** 陣立て書 AC2 の経路別の不正入力表（該当欄だけ）と、空本文・JSON null・空クエリの代表。 */
    private List<BadInput> badInputs() {
        List<BadInput> list = new ArrayList<>();
        list.add(new BadInput("GET 一覧", "必須クエリ欠落(teamId)", () -> get(BASE)));
        list.add(new BadInput("GET 一覧", "空クエリ(teamId=)", () -> get(BASE).param("teamId", "")));
        list.add(new BadInput("GET 一覧", "非数値クエリ(teamId=abc)", () -> get(BASE).param("teamId", "abc")));
        list.add(new BadInput("GET 詳細", "非数値ID", () -> get(BASE + "/{id}", "abc")));
        list.add(new BadInput("POST 作成", "本文違反(title 201 文字)", () -> post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content(createBody(TITLE_201))));
        list.add(new BadInput("POST 作成", "本文違反(必須欠落)", () -> post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content("{}")));
        list.add(new BadInput("POST 作成", "壊れた JSON", () -> post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content("{")));
        list.add(new BadInput("POST 作成", "空本文", () -> post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content("")));
        list.add(new BadInput("POST 作成", "JSON null", () -> post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content("null")));
        list.add(new BadInput("POST 作成", "必須クエリ欠落(teamId)", () -> post(BASE)
                .contentType(MediaType.APPLICATION_JSON).content(CREATE_BODY)));
        list.add(new BadInput("PATCH 更新", "本文違反(title 201 文字)", () -> patch(BASE + "/{id}", scheduleId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"" + TITLE_201 + "\"}")));
        list.add(new BadInput("PATCH 更新", "壊れた JSON", () -> patch(BASE + "/{id}", scheduleId)
                .contentType(MediaType.APPLICATION_JSON).content("{")));
        list.add(new BadInput("PATCH 更新", "非数値ID", () -> patch(BASE + "/{id}", "abc")
                .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY)));
        list.add(new BadInput("DELETE 削除", "非数値ID", () -> delete(BASE + "/{id}", "abc")));
        list.add(new BadInput("POST transition", "非数値ID", () -> post(BASE + "/{id}/transition", "abc")
                .param("status", "ADJUSTING")));
        list.add(new BadInput("POST transition", "必須クエリ欠落(status)", () -> post(BASE + "/{id}/transition", scheduleId)));
        list.add(new BadInput("POST unarchive", "非数値ID", () -> post(BASE + "/{id}/unarchive", "abc")));
        list.add(new BadInput("GET status-impact", "非数値ID", () -> get(BASE + "/{id}/status-impact", "abc")
                .param("action", "ARCHIVE")));
        list.add(new BadInput("GET status-impact", "必須クエリ欠落(action)", () -> get(BASE + "/{id}/status-impact", scheduleId)));
        list.add(new BadInput("GET summary", "非数値ID", () -> get(BASE + "/{id}/summary", "abc")));
        list.add(new BadInput("POST remind", "非数値ID", () -> post(BASE + "/{id}/remind", "abc")));
        list.add(new BadInput("POST duplicate", "非数値ID", () -> post(BASE + "/{id}/duplicate", "abc")));
        return list;
    }

    @Test
    @DisplayName("CMP-2339 AC2 前提: 閉鎖キー ON・シフトキー OFF で、現行 11 経路すべてが正常入力で 403 FEATURE_GATE_001")
    void cmp2339_フラグOFFで全11経路が正常入力で拒否される() throws Exception {
        disableFlag();

        assertThat(routes()).as("ShiftScheduleController の現行マッピング数").hasSize(11);
        for (Route route : routes()) {
            mockMvc.perform(route.valid().get().header(HttpHeaders.ACCEPT_LANGUAGE, "ja"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value(GATE_CODE));
        }
    }

    @Test
    @DisplayName("CMP-2339 AC2 シフトキー OFF なら、経路別の不正入力（本文違反・壊れた JSON・非数値 ID・必須クエリ欠落・空本文・JSON null・空クエリ）"
            + "も正常入力 OFF と同一の 403（JSON 全体・表示版ヘッダー・Cache-Control が一致し、入力由来の fieldErrors を含まない）")
    void cmp2339_フラグOFFなら不正入力も正常入力と同一の403() throws Exception {
        disableFlag();
        Map<String, Snapshot> baseline = new LinkedHashMap<>();
        for (Route route : routes()) {
            baseline.put(route.name(), snapshot(mockMvc.perform(route.valid().get()
                    .header(HttpHeaders.ACCEPT_LANGUAGE, "ja")).andReturn()));
        }
        assertThat(baseline.values()).allSatisfy(b -> assertThat(b.status()).isEqualTo(403));

        List<String> mismatches = new ArrayList<>();
        for (BadInput bad : badInputs()) {
            Snapshot expected = baseline.get(bad.route());
            assertThat(expected).as("経路 %s の基準応答", bad.route()).isNotNull();
            Snapshot actual = snapshot(mockMvc.perform(bad.request().get()
                    .header(HttpHeaders.ACCEPT_LANGUAGE, "ja")).andReturn());
            if (!actual.equals(expected)) {
                mismatches.add(bad.route() + " / " + bad.kind() + " → " + actual + "（基準 " + expected + "）");
            }
            if (actual.body() != null && actual.body().at("/error/fieldErrors").size() > 0) {
                mismatches.add(bad.route() + " / " + bad.kind() + " → 入力由来の fieldErrors を返した: " + actual.body());
            }
        }
        assertThat(mismatches)
                .as("シフトキー OFF の不正入力が、正常入力 OFF と同一の 403 FEATURE_GATE_001 にならない（引数解決がゲートより先）:%n%s",
                        String.join("\n", mismatches))
                .isEmpty();
    }

    @Test
    @DisplayName("CMP-2339 AC2 閉鎖キー OFF（シフトキー ON）でも、壊れた JSON・非数値 ID は 403 FEATURE_GATE_001（クラス単位の閉鎖キー）")
    void cmp2339_閉鎖キーOFFなら不正入力も403() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);
        setFlag(com.mannschaft.app.support.test.ExtendedScopeClosed.CLOSURE_KEY, false);

        for (BadInput bad : badInputs()) {
            MvcResult result = mockMvc.perform(bad.request().get()).andReturn();
            assertThat(result.getResponse().getStatus()).as("%s / %s: %s", bad.route(), bad.kind(),
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
            assertThat(errorCode(result)).as("%s / %s", bad.route(), bad.kind()).isEqualTo(GATE_CODE);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("CMP-2339 AC3 フラグ ON の対照: 経路別の正常 fixture で 11 経路すべて 2xx（fixture は commit し、後始末で消す）")
    void cmp2339_フラグONなら11経路が正常入力で2xx() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Tokyo"));
        Long deletable = newSchedule(ShiftScheduleStatus.DRAFT, today.plusDays(10), false);
        Long transitionable = newSchedule(ShiftScheduleStatus.PUBLISHED, today.plusDays(10), true);
        Long archived = newSchedule(ShiftScheduleStatus.ARCHIVED, today.minusDays(1), true);
        Long collecting = newSchedule(ShiftScheduleStatus.COLLECTING, today.plusDays(20), false);
        // 手動リマインドの連打防止ロック（Valkey の SET NX）。基底の Redis は mock なので、取得できた状態を置く
        org.mockito.Mockito.when(redisTemplate.opsForValue().setIfAbsent(
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(java.time.Duration.class)))
                .thenReturn(Boolean.TRUE);

        Map<String, MockHttpServletRequestBuilder> requests = new LinkedHashMap<>();
        requests.put("GET 一覧", get(BASE).param("teamId", teamId.toString()));
        requests.put("GET 詳細", get(BASE + "/{id}", scheduleId));
        requests.put("POST 作成", post(BASE).param("teamId", teamId.toString())
                .contentType(MediaType.APPLICATION_JSON).content(CREATE_BODY));
        requests.put("PATCH 更新", patch(BASE + "/{id}", collecting)
                .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY));
        requests.put("DELETE 削除", delete(BASE + "/{id}", deletable));
        requests.put("POST transition", post(BASE + "/{id}/transition", transitionable).param("status", "ADJUSTING"));
        requests.put("POST unarchive", post(BASE + "/{id}/unarchive", archived));
        requests.put("GET status-impact", get(BASE + "/{id}/status-impact", scheduleId).param("action", "ARCHIVE"));
        requests.put("GET summary", get(BASE + "/{id}/summary", scheduleId));
        requests.put("POST remind", post(BASE + "/{id}/remind", collecting));
        requests.put("POST duplicate", post(BASE + "/{id}/duplicate", scheduleId));
        assertThat(requests).hasSize(11);

        for (Map.Entry<String, MockHttpServletRequestBuilder> e : requests.entrySet()) {
            MvcResult result = mockMvc.perform(e.getValue()).andReturn();
            assertThat(result.getResponse().getStatus())
                    .as("%s: %s", e.getKey(), result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .isBetween(200, 299);
        }
    }

    @Test
    @DisplayName("CMP-2339 AC3 フラグ ON なら MVC の変換失敗（非数値 ID・壊れた JSON・必須クエリ欠落・@Valid 違反）は従来どおり 400 COMMON_001")
    void cmp2339_フラグONならMVC変換失敗は従来どおり400() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);

        List<String> unexpected = new ArrayList<>();
        for (BadInput bad : badInputs()) {
            MvcResult result = mockMvc.perform(bad.request().get().header(HttpHeaders.ACCEPT_LANGUAGE, "ja")).andReturn();
            int status = result.getResponse().getStatus();
            String code = errorCode(result);
            if (status != 400 || !"COMMON_001".equals(code)) {
                unexpected.add(bad.route() + " / " + bad.kind() + " → " + status + " " + code);
            }
        }
        assertThat(unexpected).as("フラグ ON の MVC 変換失敗が 400 COMMON_001 でない:%n%s", String.join("\n", unexpected))
                .isEmpty();

        // @Valid 違反は従来どおりフィールド名を返す（ON では入力仕様を返してよい）
        mockMvc.perform(post(BASE).param("teamId", teamId.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(createBody(TITLE_201)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                .andExpect(jsonPath("$.error.fieldErrors[0].field").value("title"));
        // 壊れた JSON・型変換・必須クエリ欠落は fieldErrors を持たない（現行）
        mockMvc.perform(post(BASE).param("teamId", teamId.toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.fieldErrors").isEmpty());
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("CMP-2339 AC3 フラグ ON で status・action の不正文字列（業務上の不正値）は MVC 変換失敗とは別の現行応答のまま")
    void cmp2339_フラグONなら業務上の不正値は現行応答() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);

        MvcResult transition = mockMvc.perform(post(BASE + "/{id}/transition", scheduleId).param("status", "NO_SUCH_STATUS"))
                .andReturn();
        MvcResult impact = mockMvc.perform(get(BASE + "/{id}/status-impact", scheduleId).param("action", "NO_SUCH_ACTION"))
                .andReturn();

        assertThat(transition.getResponse().getStatus() + " " + errorCode(transition) + " " + firstField(transition))
                .as("transition の不正 status（現行）: %s", transition.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(TRANSITION_BAD_STATUS_CONTRACT);
        assertThat(impact.getResponse().getStatus() + " " + errorCode(impact) + " " + firstField(impact))
                .as("status-impact の不正 action（現行）: %s", impact.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(IMPACT_BAD_ACTION_CONTRACT);
    }

    /**
     * 現行の実測値（試練で採取）。業務層（EnumInputParser）が値の検証で返す 400 で、fieldErrors に引数名を持つ
     * （MVC の変換失敗は fieldErrors が空）。
     */
    private static final String TRANSITION_BAD_STATUS_CONTRACT = "400 COMMON_001 status";
    private static final String IMPACT_BAD_ACTION_CONTRACT = "400 COMMON_001 action";

    private String firstField(MvcResult result) throws Exception {
        JsonNode field = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .at("/error/fieldErrors/0/field");
        return field.isMissingNode() ? "(fieldErrors なし)" : field.asText();
    }

    @Test
    @DisplayName("CMP-2339 AC6 シフトキー OFF・閉鎖キー OFF の拒否では、正常入力でも不正入力でも Facade・業務 Service・Repository・"
            + "スコープのロック・業務イベントのどれも呼ばれない（verify never 相当）")
    void cmp2339_拒否時は業務Serviceを呼ばない() throws Exception {
        AtomicInteger facadeCalls = new AtomicInteger();
        AtomicInteger serviceCalls = new AtomicInteger();
        AtomicInteger repositoryCalls = new AtomicInteger();
        AtomicInteger lockCalls = new AtomicInteger();
        Advised service = (Advised) scheduleService;
        // 注入された proxy に足しても Service の呼び出しに届かず、「0回」が空振りで緑になるため、Bean 本体に足す。
        Advised repository = SharedRepositoryProxy.of(applicationContext, ShiftScheduleRepository.class);
        Advised lock = (Advised) scopeLifecycleLockService;
        DefaultPointcutAdvisor serviceProbe = probe(serviceCalls);
        DefaultPointcutAdvisor repositoryProbe = probe(repositoryCalls);
        DefaultPointcutAdvisor lockProbe = probe(lockCalls);
        // Controller が直接呼ぶ口（ShiftScheduleFacade）は @Transactional を持たず AOP プロキシでない場合があるため、
        // Controller の実体が持つ参照を、数えるだけの包みへ一時的に差し替える（本体は実物へ委ねる）。
        Object controllerTarget = AopTestUtils.getUltimateTargetObject(scheduleController);
        Object originalFacade = ReflectionTestUtils.getField(controllerTarget, "scheduleFacade");
        assertThat(AopTestUtils.<Object>getUltimateTargetObject(originalFacade))
                .as("前提: Controller の参照は ShiftScheduleFacade の Bean")
                .isSameAs(AopTestUtils.getUltimateTargetObject(scheduleFacade));
        ProxyFactory facadeFactory = new ProxyFactory(originalFacade);
        facadeFactory.setProxyTargetClass(true);
        facadeFactory.addAdvisor(probe(facadeCalls));
        Object countingFacade = facadeFactory.getProxy();

        List<String> businessEvents = new ArrayList<>();
        // 登録の途中で失敗しても、finally で登録済みのものだけを取り除き、Facade の参照を元に戻す
        List<Map.Entry<Advised, DefaultPointcutAdvisor>> registered = new ArrayList<>();
        boolean facadeSwapped = false;
        try {
            service.addAdvisor(0, serviceProbe);
            registered.add(Map.entry(service, serviceProbe));
            repository.addAdvisor(0, repositoryProbe);
            registered.add(Map.entry(repository, repositoryProbe));
            lock.addAdvisor(0, lockProbe);
            registered.add(Map.entry(lock, lockProbe));
            facadeSwapped = true;
            ReflectionTestUtils.setField(controllerTarget, "scheduleFacade", countingFacade);
            // 段 A: シフトキー OFF
            disableFlag();
            applicationEvents.clear();
            sendAllAndExpectGate("シフトキーOFF");
            businessEvents.addAll(businessEvents());
            // 段 B: 閉鎖キー OFF・シフトキー ON
            setFlag(FLAG, true);
            setFlag(com.mannschaft.app.support.test.ExtendedScopeClosed.CLOSURE_KEY, false);
            applicationEvents.clear();
            sendAllAndExpectGate("閉鎖キーOFF");
            businessEvents.addAll(businessEvents());
        } finally {
            if (facadeSwapped) {
                ReflectionTestUtils.setField(controllerTarget, "scheduleFacade", originalFacade);
            }
            for (Map.Entry<Advised, DefaultPointcutAdvisor> r : registered) {
                r.getKey().removeAdvisor(r.getValue());
            }
        }
        assertThat(facadeCalls.get()).as("ShiftScheduleFacade（Controller 本体が直接呼ぶ口）の呼び出し回数").isZero();
        assertThat(serviceCalls.get()).as("ShiftScheduleService の呼び出し回数").isZero();
        assertThat(repositoryCalls.get()).as("ShiftScheduleRepository の呼び出し回数").isZero();
        assertThat(lockCalls.get()).as("ScopeLifecycleLockService の呼び出し回数").isZero();
        assertThat(businessEvents).as("拒否の間に発行された業務イベント").isEmpty();
    }

    /** 全 11 経路の正常入力と、経路別の不正入力を送り、どれも 403 FEATURE_GATE_001 であることを確かめる。 */
    private void sendAllAndExpectGate(String phase) throws Exception {
        for (Route route : routes()) {
            MvcResult result = mockMvc.perform(route.valid().get()).andReturn();
            assertThat(result.getResponse().getStatus()).as("%s 正常入力 %s", phase, route.name()).isEqualTo(403);
            assertThat(errorCode(result)).as("%s 正常入力 %s", phase, route.name()).isEqualTo(GATE_CODE);
        }
        for (BadInput bad : badInputs()) {
            MvcResult result = mockMvc.perform(bad.request().get()).andReturn();
            assertThat(result.getResponse().getStatus()).as("%s 不正入力 %s / %s", phase, bad.route(), bad.kind())
                    .isEqualTo(403);
            assertThat(errorCode(result)).as("%s 不正入力 %s / %s", phase, bad.route(), bad.kind()).isEqualTo(GATE_CODE);
        }
    }

    /** 記録したイベントのうち、アプリの業務イベント（com.mannschaft の型。Spring 自身の要求処理イベント等は除く）。 */
    private List<String> businessEvents() {
        return applicationEvents.stream()
                .map(e -> e instanceof PayloadApplicationEvent<?> p ? p.getPayload() : e)
                .map(e -> e.getClass().getName())
                .filter(name -> name.startsWith("com.mannschaft."))
                .toList();
    }

    private static DefaultPointcutAdvisor probe(AtomicInteger counter) {
        return new DefaultPointcutAdvisor((MethodInterceptor) inv -> {
            counter.incrementAndGet();
            return inv.proceed();
        });
    }

    /** 403 の比較単位（status・エラー JSON 全体・表示版ヘッダー・Cache-Control）。 */
    private record Snapshot(int status, JsonNode body, String viewHeader, String cacheControl) {
    }

    private Snapshot snapshot(MvcResult result) throws Exception {
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = raw.isBlank() ? null : objectMapper.readTree(raw);
        return new Snapshot(result.getResponse().getStatus(), body,
                result.getResponse().getHeader(com.mannschaft.app.common.featuregate.ExtendedScopeView.HEADER_NAME),
                result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL));
    }

    private String errorCode(MvcResult result) throws Exception {
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return "(本文なし)";
        }
        JsonNode code = objectMapper.readTree(raw).at("/error/code");
        return code.isMissingNode() ? "(コードなし)" : code.asText();
    }

    private static String createBody(String title) {
        return "{\"title\":\"" + title + "\",\"periodType\":\"WEEKLY\",\"startDate\":\"2026-04-01\",\"endDate\":\"2026-04-07\"}";
    }

    private Long newSchedule(ShiftScheduleStatus status, LocalDate endDate, boolean published) {
        return transactionTemplate.execute(tx -> newScheduleInTx(status, endDate, published));
    }

    private Long newScheduleInTx(ShiftScheduleStatus status, LocalDate endDate, boolean published) {
        Long id = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("CMP2339 " + status + " " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(endDate.minusDays(6))
                .endDate(endDate)
                .status(status)
                .publishedAt(published ? LocalDateTime.of(2026, 5, 20, 10, 0) : null)
                .publishedBy(published ? adminId : null)
                .publicationGeneration(published ? 3L : 0L)
                .createdBy(adminId)
                .build()).getId();
        em.flush();
        em.clear();
        return id;
    }

    /**
     * commit した fixture（この試験の利用者・チームを指す行）を消す。ID はこの試験が作った自動採番の値だけを対象にする
     * （{@code ExtendedScopeInScopePatrolIT} の後始末と同じ方式）。
     */
    private void cleanupCommittedFixture() {
        Long team = teamId;
        Long user = adminId;
        jdbcTemplate.execute((ConnectionCallback<Void>) con -> {
            try (java.sql.Statement st = con.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS = 0");
                try {
                    java.util.Map<String, java.util.Set<String>> tables = new LinkedHashMap<>();
                    try (var rs = st.executeQuery("SELECT c.table_name, c.column_name FROM information_schema.columns c "
                            + "JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name "
                            + "WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE' "
                            + "AND c.column_name IN ('user_id','team_id','scope_type','scope_id','created_by')")) {
                        while (rs.next()) {
                            tables.computeIfAbsent(rs.getString(1), k -> new java.util.LinkedHashSet<>()).add(rs.getString(2));
                        }
                    }
                    for (Map.Entry<String, java.util.Set<String>> t : tables.entrySet()) {
                        java.util.Set<String> cols = t.getValue();
                        List<String> conds = new ArrayList<>();
                        if (cols.contains("user_id")) {
                            conds.add("user_id = " + user);
                        }
                        if (cols.contains("team_id")) {
                            conds.add("team_id = " + team);
                        }
                        if (cols.contains("created_by") && "shift_schedules".equals(t.getKey())) {
                            conds.add("created_by = " + user);
                        }
                        if (cols.contains("scope_type") && cols.contains("scope_id")) {
                            conds.add("(scope_type = 'TEAM' AND scope_id = " + team + ")");
                        }
                        if (!conds.isEmpty()) {
                            st.executeUpdate("DELETE FROM `" + t.getKey() + "` WHERE " + String.join(" OR ", conds));
                        }
                    }
                    st.executeUpdate("DELETE FROM users WHERE id = " + user);
                    st.executeUpdate("DELETE FROM teams WHERE id = " + team);
                } finally {
                    st.execute("SET FOREIGN_KEY_CHECKS = 1");
                }
            }
            return null;
        });
    }

    private void setFlag(String key, boolean enabled) {
        FeatureFlagEntity entity = featureFlagRepository.findByFlagKey(key)
                .orElseGet(() -> FeatureFlagEntity.builder().flagKey(key).description("CMP-261012-2339 試練用").build());
        entity.updateFlag(enabled, null);
        featureFlagRepository.save(entity);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private void disableFlag() {
        FeatureFlagEntity entity = featureFlagRepository.findByFlagKey(FLAG)
                .orElseGet(() -> FeatureFlagEntity.builder()
                        .flagKey(FLAG)
                        .description("CMP-260909-2151 試練用: シフト機能の停止フラグ")
                        .build());
        entity.updateFlag(false, null);
        featureFlagRepository.save(entity);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'CMP2151', 'テスト', 'CMP2151 テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
