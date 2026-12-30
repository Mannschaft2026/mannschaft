package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 範囲外 API の閉鎖（陣 A1）の実 HTTP 統合試験。受け入れ条件 AC1〜5・8・9・13 と、テスト既定 ON（AC12 の前提）。
 *
 * <h2>何を固めるか</h2>
 * <ul>
 *   <li>閉鎖キー {@value ExtendedScopeClosed#CLOSURE_KEY} が OFF のとき、範囲外の主要パッケージの代表 Controller は
 *       <b>誰が叩いても</b>（スコープ ADMIN・MEMBER・非所属・他テナント ADMIN・SYSTEM_ADMIN）403 {@code FEATURE_GATE_001}。
 *       業務側の 403（{@code @PreAuthorize}・サービス内認可）や 404 より先に閉鎖が効く（AC1/AC2）。</li>
 *   <li>未認証は従来どおり Security が 401（AC3）。permitAll の範囲外パスは未認証の URL 直打ちでも 403（AC4）。</li>
 *   <li>受信口（Stripe・Stripe Connect・広告請求書・LINE・Incoming Webhook）は正しい形の POST でも 403 で、DB に一切書かない（AC5）。</li>
 *   <li>範囲内の代表 API は閉鎖 OFF でも従来どおり（AC8）。管理 API で閉鎖キーを ON にするとキャッシュが落ち、
 *       直後から範囲外が従来応答に戻る（AC9）。非 JSON を返す範囲外 API も Accept によらず 403（AC13）。</li>
 * </ul>
 *
 * <h2>構成キーを増やさない（規約31）</h2>
 * <p>{@code @MockitoSpyBean} 等の override は一切置かず、基底 {@link AbstractMySqlIntegrationTest} の共有コンテキストに乗る。
 * 「サービス未呼び出し・副作用なし」は、(1) 応答が {@code FEATURE_GATE_001}（{@link FeatureGateAspect} が
 * Controller 本体の {@code proceed()} より前でだけ投げる）であること、(2) 書込み系は対象テーブルの
 * {@code CHECKSUM TABLE} が前後で不変であること、で確かめる。</p>
 *
 * <h2>閉鎖 OFF の表し方</h2>
 * <p>閉鎖を検証するテストメソッドには {@link ExtendedScopeClosed} 札を付ける。札の解釈（各テスト前に閉鎖キーを
 * {@code is_enabled=0} の行として upsert し、キャッシュを落とす）と、札なしテストの既定 ON は、全体の
 * {@code TestExecutionListener}（出陣で作る）が受け持つ。</p>
 */
@DisplayName("範囲外 API の閉鎖（陣 A1）実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeClosureIT extends AbstractMySqlIntegrationTest {

    private static final String CLOSURE_KEY = ExtendedScopeClosed.CLOSURE_KEY;
    private static final String GATE_CODE = "FEATURE_GATE_001";

    // 固定 ID の認証主体（他試験の自動採番と衝突しない高位の値）
    private static final long SCOPE_ADMIN_ID = 926_120_401L;
    private static final long SCOPE_MEMBER_ID = 926_120_402L;
    private static final long OUTSIDER_ID = 926_120_403L;
    private static final long OTHER_TENANT_ADMIN_ID = 926_120_404L;
    private static final long SYSTEM_ADMIN_ID = 926_120_405L;

    /** 受信口が書き込みうるテーブル（AC5 の副作用 0 の観測点）。 */
    private static final List<String> WEBHOOK_SIDE_EFFECT_TABLES = List.of(
            "stripe_webhook_events", "member_payments", "ad_invoices",
            "line_message_logs", "incoming_webhook_tokens", "webhook_delivery_logs");

    /** 本クラスが作るチーム・組織の slug 接頭辞（後始末で自分の行だけを特定する）。 */
    private static final String FIXTURE_SLUG_PREFIX = "a1-closure-";

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private FeatureFlagService featureFlagService;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        if (fixture != null && rowExists("teams", fixture.teamId())) {
            return;
        }
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    /**
     * クラス内で共有するため明示 commit した fixture（固定 ID の認証主体・所属・権限ロール・チーム・組織）を後始末する。
     *
     * <p>残すと同じテスト JVM の後続クラスへ漏れる。とくに SCOPE_MEMBER の memberships 2 行（TEAM/ORGANIZATION）は
     * user_roles を持たないため、表全体の差分を数える整合性クエリ（{@code countOnlyInMemberships}）を +2 に汚染する
     * （merge queue の shard で MembershipUserRoleConsistencyRepositoryIntegrationTest が落ちた実例）。
     * 自分が作った行だけを、固定ユーザー ID と本クラスの slug 接頭辞で特定して消す。</p>
     */
    @AfterAll
    static void cleanupFixture(@Autowired JdbcTemplate jdbc) {
        String userIds = Arrays.stream(Persona.values())
                .map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b)
                .orElseThrow();
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (" + userIds + ")");
        jdbc.update("DELETE FROM memberships WHERE user_id IN (" + userIds + ")");
        jdbc.update("DELETE FROM users WHERE id IN (" + userIds + ")");
        jdbc.update("DELETE FROM teams WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        jdbc.update("DELETE FROM organizations WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        fixture = null;
    }

    // =====================================================================
    // AC1 / AC2: 範囲外の代表 Controller（認証済み・閉鎖 OFF）
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("authorizedCases")
    @ExtendedScopeClosed
    @DisplayName("(AC1) 閉鎖OFFでは権限あり（スコープADMIN / SYSTEM_ADMIN）でも範囲外は403 FEATURE_GATE_001・書込みなし")
    void 権限ありでも範囲外は閉鎖で403(OutOfScope endpoint, Persona persona) throws Exception {
        assertClosedFor(endpoint, persona);
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("unauthorizedCases")
    @ExtendedScopeClosed
    @DisplayName("(AC2) 閉鎖OFFでは MEMBER・非所属・他テナントADMIN でも業務403/404ではなく403 FEATURE_GATE_001")
    void 権限なし他テナントでも範囲外は閉鎖で403(OutOfScope endpoint, Persona persona) throws Exception {
        assertClosedFor(endpoint, persona);
    }

    private void assertClosedFor(OutOfScope endpoint, Persona persona) throws Exception {
        Map<String, Object> before = checksums(endpoint.writeTables);

        mockMvc.perform(build(endpoint.method, endpoint.path, endpoint.body).with(as(persona)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));

        assertThat(checksums(endpoint.writeTables))
                .as("閉鎖で拒否されたのだから %s は DB に書かない", endpoint)
                .isEqualTo(before);
    }

    static Stream<Arguments> authorizedCases() {
        return Arrays.stream(OutOfScope.values())
                .map(e -> Arguments.of(e, e.systemAdminOnly ? Persona.SYSTEM_ADMIN : Persona.SCOPE_ADMIN));
    }

    static Stream<Arguments> unauthorizedCases() {
        return Arrays.stream(OutOfScope.values())
                .filter(e -> !e.systemAdminOnly)
                .flatMap(e -> Stream.of(Persona.SCOPE_MEMBER, Persona.OUTSIDER, Persona.OTHER_TENANT_ADMIN)
                        .map(p -> Arguments.of(e, p)));
    }

    // =====================================================================
    // AC3: 未認証で非公開の範囲外パス → 401（従来どおり）
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = OutOfScope.class, names = {"CORKBOARD_LIST", "EVENT_PUBLISH", "TOURNAMENT_LIST"})
    @ExtendedScopeClosed
    @DisplayName("(AC3) 未認証で非公開の範囲外パスは閉鎖OFFでも従来どおり401")
    void 未認証の非公開範囲外パスは401(OutOfScope endpoint) throws Exception {
        mockMvc.perform(build(endpoint.method, endpoint.path, endpoint.body))
                .andExpect(status().isUnauthorized());
    }

    // =====================================================================
    // AC4: permitAll の範囲外パスに未認証で URL 直打ち → 403
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(PublicOutOfScope.class)
    @ExtendedScopeClosed
    @DisplayName("(AC4) permitAll の範囲外パスに未認証で URL 直打ちしても閉鎖OFFなら403 FEATURE_GATE_001")
    void permitAllの範囲外パスは未認証でも403(PublicOutOfScope endpoint) throws Exception {
        if (endpoint.featureKeyToOpen != null) {
            // メソッド単位の機能別キー（例: 公開マーケット）は開け、閉鎖キーだけで閉じることを確かめる
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, endpoint.featureKeyToOpen);
        }

        mockMvc.perform(build(endpoint.method, endpoint.path, endpoint.body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    // =====================================================================
    // AC5: 受信口（補正2）に正しい形の POST → 403・副作用なし
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(Receiver.class)
    @ExtendedScopeClosed
    @DisplayName("(AC5) 受信口は正しい形のPOSTでも閉鎖OFFなら署名検証より前に403 FEATURE_GATE_001・DB書込み0")
    void 受信口は閉鎖で403かつ副作用なし(Receiver receiver) throws Exception {
        Map<String, Object> before = checksums(WEBHOOK_SIDE_EFFECT_TABLES);

        MockHttpServletRequestBuilder builder = build(HttpMethod.POST, receiver.path, receiver.body)
                .header(receiver.signatureHeader, receiver.signatureValue);
        mockMvc.perform(builder)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));

        assertThat(checksums(WEBHOOK_SIDE_EFFECT_TABLES))
                .as("受信口 %s は閉鎖中に DB へ一切書かない", receiver)
                .isEqualTo(before);
    }

    // =====================================================================
    // AC8: 範囲内の代表 API は閉鎖 OFF でも従来どおり
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(InScope.class)
    @ExtendedScopeClosed
    @DisplayName("(AC8) 範囲内の代表API（auth・team・schedule・chat・publicview・postal・都道府県マスタ）は閉鎖OFFでも従来どおり")
    void 範囲内は閉鎖OFFでも従来どおり(InScope endpoint) throws Exception {
        MockHttpServletRequestBuilder builder = build(endpoint.method, endpoint.path, endpoint.body);
        if (endpoint.persona != null) {
            builder = builder.with(as(endpoint.persona));
        }

        MvcResult result = mockMvc.perform(builder).andReturn();

        assertThat(result.getResponse().getContentAsString())
                .as("範囲内 %s が閉鎖キーで拒否されていない", endpoint)
                .doesNotContain(GATE_CODE);
        assertThat(result.getResponse().getStatus())
                .as("範囲内 %s の従来の応答", endpoint)
                .isEqualTo(endpoint.expectedStatus);
    }

    // =====================================================================
    // AC9: 管理 API で閉鎖キー ON → キャッシュ evict、直後から範囲外が従来応答
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC9) 管理APIで閉鎖キーをONにすると直後から範囲外が従来応答に戻り、OFFに戻すと直後から再び403")
    void 管理APIの切替がキャッシュを越えて直後に効く() throws Exception {
        String corkboards = path("/api/v1/teams/{team}/corkboards");

        // 閉鎖中（この GET で false がキャッシュに載る）
        mockMvc.perform(get(corkboards).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));

        switchClosureKey(true);
        mockMvc.perform(get(corkboards).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk());

        switchClosureKey(false);
        mockMvc.perform(get(corkboards).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    private void switchClosureKey(boolean enabled) throws Exception {
        mockMvc.perform(put("/api/v1/system-admin/feature-flags/" + CLOSURE_KEY)
                        .with(as(Persona.SYSTEM_ADMIN))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isEnabled\":" + enabled + "}"))
                .andExpect(status().isOk());
    }

    // =====================================================================
    // AC13: 非 JSON を返す範囲外エンドポイントも Accept によらず 403（406/500 にならない）
    // =====================================================================

    @ParameterizedTest(name = "{0} Accept={1}")
    @MethodSource("nonJsonCases")
    @ExtendedScopeClosed
    @DisplayName("(AC13) 広告ピクセル・配信停止HTML・PDF/CSVダウンロードも Accept によらず閉鎖で403（406/500にならない）")
    void 非JSONの範囲外APIもAcceptによらず403(NonJson endpoint, String accept) throws Exception {
        MockHttpServletRequestBuilder builder = get(path(endpoint.path));
        if (endpoint.persona != null) {
            builder = builder.with(as(endpoint.persona));
        }
        if (!accept.isEmpty()) {
            builder = builder.header(HttpHeaders.ACCEPT, accept);
        }

        MvcResult result = mockMvc.perform(builder).andReturn();

        assertThat(result.getResponse().getStatus())
                .as("%s (Accept=%s) は 406/500 ではなく 403。本文: %s", endpoint, accept,
                        result.getResponse().getContentAsString())
                .isEqualTo(403);
        assertThat(result.getResponse().getContentType())
                .as("%s (Accept=%s) の閉鎖応答は application/json", endpoint, accept)
                .startsWith(MediaType.APPLICATION_JSON_VALUE);
        assertThat(com.jayway.jsonpath.JsonPath.<String>read(result.getResponse().getContentAsString(), "$.error.code"))
                .as("%s (Accept=%s) の error.code", endpoint, accept)
                .isEqualTo(GATE_CODE);
    }

    static Stream<Arguments> nonJsonCases() {
        return Arrays.stream(NonJson.values())
                .flatMap(e -> Stream.of(e.nativeAccept, "*/*", "", MediaType.APPLICATION_JSON_VALUE + ", " + e.nativeAccept)
                        .map(accept -> Arguments.of(e, accept)));
    }

    // =====================================================================
    // AC12 の前提: 札なしのテストでは閉鎖キーが既定 ON
    // =====================================================================

    @Test
    @DisplayName("(AC12前提) @ExtendedScopeClosed の無いテストでは閉鎖キーが既定ONで、範囲外が従来どおり到達できる")
    void 札なしのテストでは閉鎖キーが既定ON() throws Exception {
        assertThat(featureFlagService.isEnabled(CLOSURE_KEY))
                .as("全体の TestExecutionListener が各テスト前に閉鎖キーを ON にしている")
                .isTrue();

        mockMvc.perform(get(path("/api/v1/teams/{team}/corkboards")).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk());
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(札の契約) @ExtendedScopeClosed のテストでは閉鎖キーが is_enabled=0 の行として置かれている")
    void 札付きのテストでは閉鎖キーがOFFの行として置かれる() {
        assertThat(featureFlagService.isEnabled(CLOSURE_KEY)).isFalse();
        assertThat(featureFlagRepository.findByFlagKey(CLOSURE_KEY))
                .as("行を消すのではなく 0 の行を置く（本番 seed と同じ形。管理APIで ON に切り替えられる）")
                .hasValueSatisfying(flag -> assertThat(flag.getIsEnabled()).isFalse());
    }

    // =====================================================================
    // 代表表
    // =====================================================================

    /** 認証が要る範囲外の代表（主要パッケージから表駆動で選ぶ）。 */
    enum OutOfScope {
        /** event: {@code @PreAuthorize(isScopeMember)} 付き。業務側の認可より閉鎖が先に効くことを固める。 */
        EVENT_LIST(HttpMethod.GET, "/api/v1/teams/{team}/events", null, List.of(), false),
        /** event: 本体でスコープ認可・存在確認をする POST（存在しない ID でも 404 ではなく閉鎖の 403）。 */
        EVENT_PUBLISH(HttpMethod.POST, "/api/v1/teams/{team}/events/999999999/publish", null,
                List.of("events"), false),
        /** corkboard: 作成 POST。閉鎖中は corkboards に行が増えない。 */
        CORKBOARD_CREATE(HttpMethod.POST, "/api/v1/teams/{team}/corkboards", "{\"name\":\"a1-closure\"}",
                List.of("corkboards"), false),
        CORKBOARD_LIST(HttpMethod.GET, "/api/v1/teams/{team}/corkboards", null, List.of(), false),
        PARKING(HttpMethod.GET, "/api/v1/teams/{team}/parking/spaces", null, List.of(), false),
        TIMETABLE(HttpMethod.GET, "/api/v1/teams/{team}/timetables", null, List.of(), false),
        TOURNAMENT_LIST(HttpMethod.GET, "/api/v1/organizations/{org}/tournaments", null, List.of(), false),
        VILLAGE_CATEGORY(HttpMethod.GET, "/api/v1/village-categories", null, List.of(), false),
        BUDGET(HttpMethod.GET, "/api/v1/budget/fiscal-years/999999999", null, List.of(), false),
        /** payment: {@code hasRole('SYSTEM_ADMIN')}。権限あり＝SYSTEM_ADMIN（URL 単位で SYSTEM_ADMIN 専用のため AC2 の対象外）。 */
        FEE_POLICY(HttpMethod.GET, "/api/v1/system-admin/fee-policies", null, List.of(), true),
        /**
         * 範囲内 Controller のメソッド単位閉鎖（陣 A3-2・決済無効）: 通知クレジットのパッケージ一覧（購入画面の商品）。
         * 閉鎖中は無料枠で止める運用（マスター裁可 3）のため、購入導線ごと閉じる。
         */
        NOTIFICATION_CREDIT_PACKAGES(HttpMethod.GET, "/api/v1/notification-credits/packages", null, List.of(), false),
        /**
         * 同上: 通知クレジットの購入 Checkout（Stripe）。閉鎖中は購入レコードが作られないため、購入完了 Webhook
         * （受信口も A1 で閉鎖）→ {@code PlatformReceiptIssueListener} の領収書発行にも到達しない。
         */
        NOTIFICATION_CREDIT_CHECKOUT(HttpMethod.POST, "/api/v1/organizations/{org}/notification-credits/checkout",
                "{\"packageId\":1}", List.of("notification_credit_purchases", "receipts"), false);

        final HttpMethod method;
        final String path;
        final String body;
        final List<String> writeTables;
        final boolean systemAdminOnly;

        OutOfScope(HttpMethod method, String path, String body, List<String> writeTables, boolean systemAdminOnly) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.writeTables = writeTables;
            this.systemAdminOnly = systemAdminOnly;
        }
    }

    /** SecurityConfig で permitAll の範囲外パス（未認証の URL 直打ち）。 */
    enum PublicOutOfScope {
        PUBLIC_TOURNAMENTS(HttpMethod.GET, "/api/v1/public/organizations/{org}/tournaments", null, null),
        EMBED_BRACKET(HttpMethod.GET, "/api/v1/embed/organizations/{org}/tournaments/999999999/bracket", null, null),
        TOURNAMENT_FOLDERS(HttpMethod.GET, "/api/v1/tournaments/999999999/folders", null, null),
        PUBLIC_TEAM_FAQ(HttpMethod.GET, "/api/v1/public/teams/{team}/faqs", null, null),
        PUBLIC_ORG_FAQ(HttpMethod.GET, "/api/v1/public/organizations/{orgSlug}/faqs", null, null),
        PUBLIC_MARKET_LISTINGS(HttpMethod.GET, "/api/v1/public/market/listings", null, "FEATURE_MARKET_ENABLED"),
        PUBLIC_MARKET_SUMMARY(HttpMethod.GET, "/api/v1/public/market/summary", null, "FEATURE_MARKET_ENABLED"),
        PUBLIC_BILLING_PLANS(HttpMethod.GET, "/api/v1/public/billing/plans?scopeKind=TEAM", null, null),
        FILE_LINK_ACCESS(HttpMethod.POST, "/api/v1/public/file-links/a1-no-such-token/access", null, null),
        FILE_LINK_DOWNLOAD_URL(HttpMethod.POST, "/api/v1/public/file-links/a1-no-such-token/download-url", null, null),
        PAGE_VIEWS(HttpMethod.POST, "/api/v1/page-views",
                "{\"scope\":\"TEAM\",\"scopeId\":1,\"contentType\":\"PAGE\",\"contentId\":1,"
                        + "\"url\":\"/teams/1\",\"title\":\"a1\"}", null),
        AD_CLICK(HttpMethod.POST, "/api/v1/ads/1/click", "{\"campaignId\":1}", null),
        BILLING_CHECKOUT_SUCCESS(HttpMethod.GET, "/billing/checkout/success?state=a1", null, null),
        BILLING_CHECKOUT_CANCEL(HttpMethod.GET, "/billing/checkout/cancel?state=a1", null, null),
        BILLING_PORTAL_RETURN(HttpMethod.GET, "/billing/portal/return?state=a1", null, null),
        BILLING_PAYMENT_ACTION_RETURN(HttpMethod.GET, "/billing/payment-action/return", null, null);

        final HttpMethod method;
        final String path;
        final String body;
        final String featureKeyToOpen;

        PublicOutOfScope(HttpMethod method, String path, String body, String featureKeyToOpen) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.featureKeyToOpen = featureKeyToOpen;
        }
    }

    /** 補正2 の受信口（permitAll・署名検証つき）。 */
    enum Receiver {
        STRIPE("/api/v1/webhooks/stripe", "Stripe-Signature", "t=1700000000,v1=a1closure",
                "{\"id\":\"evt_a1_closure\",\"object\":\"event\",\"type\":\"invoice.paid\",\"data\":{\"object\":{}}}"),
        STRIPE_CONNECT("/api/v1/webhooks/stripe/connect", "Stripe-Signature", "t=1700000000,v1=a1closure",
                "{\"id\":\"evt_a1_connect\",\"object\":\"event\",\"type\":\"account.updated\",\"data\":{\"object\":{}}}"),
        STRIPE_AD_INVOICES("/api/v1/webhooks/stripe/ad-invoices", "Stripe-Signature", "t=1700000000,v1=a1closure",
                "{\"id\":\"evt_a1_ad\",\"object\":\"event\",\"type\":\"invoice.paid\",\"data\":{\"object\":{}}}"),
        LINE("/api/v1/line/webhook/a1-closure-secret", "X-Line-Signature", "a1closure",
                "{\"destination\":\"Ua1\",\"events\":[]}"),
        INCOMING("/api/v1/webhooks/incoming/a1-closure-token", "X-Request-Id", "a1closure", "{\"text\":\"a1 closure\"}");

        final String path;
        final String signatureHeader;
        final String signatureValue;
        final String body;

        Receiver(String path, String signatureHeader, String signatureValue, String body) {
            this.path = path;
            this.signatureHeader = signatureHeader;
            this.signatureValue = signatureValue;
            this.body = body;
        }
    }

    /** 範囲内の代表（閉鎖 OFF でも従来どおり）。 */
    enum InScope {
        /** 未登録メールでのログイン失敗。現契約（試練時点の実測）は 400。閉鎖キーで 403 に変わらないことを見る。 */
        AUTH_LOGIN(HttpMethod.POST, "/api/v1/auth/login",
                "{\"email\":\"a1-closure-nobody@example.com\",\"password\":\"wrong-password-a1\"}", null, 400),
        TEAM_SEARCH(HttpMethod.GET, "/api/v1/teams/search?keyword=a1", null, Persona.OUTSIDER, 200),
        MY_SCHEDULES(HttpMethod.GET, "/api/v1/me/schedules?from=2026-12-01T00:00:00&to=2026-12-31T23:59:59",
                null, Persona.SCOPE_MEMBER, 200),
        CHAT_CHANNELS(HttpMethod.GET, "/api/v1/chat/channels", null, Persona.SCOPE_MEMBER, 200),
        PUBLIC_ORGANIZATION(HttpMethod.GET, "/api/v1/public/organizations/{orgSlug}", null, null, 200),
        POSTAL_POLICIES(HttpMethod.GET, "/api/v1/postal-code/policies", null, null, 200),
        MASTER_PREFECTURES(HttpMethod.GET, "/api/v1/master/prefectures", null, Persona.OUTSIDER, 200),
        /** 通知クレジットの残高（陣 A3-2）: 購入は閉じても、無料枠の残量表示は閉鎖中も組織 ADMIN が見られる。 */
        NOTIFICATION_CREDIT_BALANCE(HttpMethod.GET, "/api/v1/organizations/{org}/notification-credits/balance",
                null, Persona.SCOPE_ADMIN, 200),
        /**
         * ペイウォール判定（陣 A3-2・決済無効＝無料扱い）: 閉鎖中も到達でき、閉鎖の 403 ではなく従来の判定
         * （存在しないコンテンツは 404 {@code PAYMENT_*}）を返す。有料設定を無料扱いにする中身は単体・契約試験で固める。
         */
        CONTENT_GATE_CHECK(HttpMethod.GET, "/api/v1/content-gates/check?contentType=POST&contentId=999999999",
                null, Persona.SCOPE_MEMBER, 404);

        final HttpMethod method;
        final String path;
        final String body;
        final Persona persona;
        final int expectedStatus;

        InScope(HttpMethod method, String path, String body, Persona persona, int expectedStatus) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.persona = persona;
            this.expectedStatus = expectedStatus;
        }
    }

    /** 非 JSON を返す範囲外（AC13）。 */
    enum NonJson {
        AD_OPEN_PIXEL("/api/v1/ads/pixels/open?token=a1-closure", MediaType.IMAGE_GIF_VALUE, null),
        AD_UNSUBSCRIBE_HTML("/api/v1/ads/unsubscribe?token=a1-closure", MediaType.TEXT_HTML_VALUE, null),
        SHIFT_PDF("/api/v1/shifts/schedules/999999999/pdf", MediaType.APPLICATION_PDF_VALUE, Persona.SCOPE_ADMIN),
        BUDGET_CSV("/api/v1/budget/fiscal-years/999999999/export", "text/csv", Persona.SCOPE_ADMIN);

        final String path;
        final String nativeAccept;
        final Persona persona;

        NonJson(String path, String nativeAccept, Persona persona) {
            this.path = path;
            this.nativeAccept = nativeAccept;
            this.persona = persona;
        }
    }

    enum Persona {
        /** 対象チーム・組織の ADMIN（user_roles）。 */
        SCOPE_ADMIN(SCOPE_ADMIN_ID, "USER"),
        /** 対象チーム・組織の MEMBER（memberships）。 */
        SCOPE_MEMBER(SCOPE_MEMBER_ID, "USER"),
        /** どこにも所属しない認証済みユーザー。 */
        OUTSIDER(OUTSIDER_ID, "USER"),
        /** 別のチーム・組織（他テナント）の ADMIN。 */
        OTHER_TENANT_ADMIN(OTHER_TENANT_ADMIN_ID, "USER"),
        /** プラットフォームの SYSTEM_ADMIN。 */
        SYSTEM_ADMIN(SYSTEM_ADMIN_ID, "SYSTEM_ADMIN");

        final long userId;
        final String role;

        Persona(long userId, String role) {
            this.userId = userId;
            this.role = role;
        }
    }

    // =====================================================================
    // 補助
    // =====================================================================

    private record Fixture(Long teamId, Long orgId, String orgSlug, Long otherTeamId, Long otherOrgId) {
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A1閉鎖 対象チーム", FIXTURE_SLUG_PREFIX + "team-" + suffix);
        String orgSlug = FIXTURE_SLUG_PREFIX + "org-" + suffix;
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "A1閉鎖 対象組織", orgSlug);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "A1閉鎖 他テナントチーム",
                FIXTURE_SLUG_PREFIX + "other-team-" + suffix);
        Long otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "A1閉鎖 他テナント組織",
                FIXTURE_SLUG_PREFIX + "other-org-" + suffix);

        for (long id : new long[]{SCOPE_ADMIN_ID, SCOPE_MEMBER_ID, OUTSIDER_ID, OTHER_TENANT_ADMIN_ID, SYSTEM_ADMIN_ID}) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        // ADMIN は本番と同じく「所属（memberships）＋権限ロール（user_roles）」の両方を持つ
        insertAdmin(SCOPE_ADMIN_ID, teamId, orgId);
        MembershipTestHelper.insertMembership(em, SCOPE_MEMBER_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, SCOPE_MEMBER_ID, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        insertAdmin(OTHER_TENANT_ADMIN_ID, otherTeamId, otherOrgId);
        if (!hasSystemAdminRole()) {
            MembershipTestHelper.insertUserRole(em, SYSTEM_ADMIN_ID, "SYSTEM_ADMIN", null, null);
        }
        return new Fixture(teamId, orgId, orgSlug, otherTeamId, otherOrgId);
    }

    private void insertAdmin(long userId, Long teamId, Long orgId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", null, orgId);
    }

    private boolean hasSystemAdminRole() {
        Number n = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                                + "WHERE ur.user_id = :uid AND r.name = 'SYSTEM_ADMIN'")
                .setParameter("uid", SYSTEM_ADMIN_ID)
                .getSingleResult();
        return n.longValue() > 0;
    }

    private boolean rowExists(String table, Long id) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id = ?", Integer.class, id);
        return n != null && n > 0;
    }

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles(persona.role);
    }

    private static String path(String template) {
        return template
                .replace("{team}", String.valueOf(fixture.teamId()))
                .replace("{orgSlug}", fixture.orgSlug())
                .replace("{org}", String.valueOf(fixture.orgId()));
    }

    private static MockHttpServletRequestBuilder build(HttpMethod method, String template, String body) {
        MockHttpServletRequestBuilder builder = request(method, path(template));
        if (body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return builder;
    }

    private Map<String, Object> checksums(List<String> tables) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String table : tables) {
            result.put(table, jdbc.queryForMap("CHECKSUM TABLE " + table).get("Checksum"));
        }
        return result;
    }
}
