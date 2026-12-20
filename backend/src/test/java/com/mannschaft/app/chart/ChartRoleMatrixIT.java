package com.mannschaft.app.chart;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.chart.entity.ChartFormulaEntity;
import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartFormulaRepository;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261205-2113（カルテの認可漏れ）: ロール × 管理経路の認可マトリクス（実 MySQL + 実 Spring MVC）。
 *
 * <p>カルテ（要配慮個人情報）の管理経路（一覧・詳細・PDF・顧客別一覧・経過グラフ・薬剤レシピ・問診票・作成・更新・
 * コピー・共有・ピン・削除・身体チャート・写真）は、<b>ADMIN と MANAGE_CHARTS を持つ DEPUTY_ADMIN だけ</b>に許す
 * （F07.4 §対象ロール）。それ以外（権限なしの DEPUTY_ADMIN・MEMBER・SUPPORTER・GUEST・非所属・他チームの ADMIN・
 * チームに在籍しない SYSTEM_ADMIN・カルテの顧客本人）は 403 COMMON_002 で、本文を返さない。</p>
 *
 * <p>金型: {@code ChartScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 手動 SecurityContext）と
 * {@code ShiftManagePermissionMatrixContractIT}（DEPUTY_ADMIN への権限付与は
 * {@link MembershipTestHelper#grantTeamDeputyPermission} の権限グループ経由）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261205-2113 カルテ ロール×管理経路の認可マトリクス")
class ChartRoleMatrixIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_CHARTS = "MANAGE_CHARTS";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChartRecordRepository chartRecordRepository;
    @Autowired private ChartFormulaRepository chartFormulaRepository;
    @Autowired private ChartPhotoRepository chartPhotoRepository;

    /**
     * 外部ストレージ（presign・実体の読み書き）をモックする。
     *
     * <p>詳細・更新の応答は写真ごとに {@code StorageService#generateDownloadUrl} で署名し、PDF は
     * {@code StorageService#download} で実体を読む。test プロファイルでは R2 の資格情報が空で AWS SDK の
     * 既定資格情報チェーンに落ちるため、資格情報の無い CI では presign が STORAGE_004（500）になる。
     * 金型: {@code CirculationExportScopeContractIT}（具象 {@link R2StorageService} を bean 名
     * {@code r2StorageService} で置換し、{@code addFilters=false} の既存共有 context と同じ構成にそろえる）。</p>
     */
    @MockitoBean private R2StorageService r2StorageService;

    @PersistenceContext private EntityManager em;

    /** ロール（観測者）。 */
    enum Role {
        ADMIN, DEPUTY_WITH_MANAGE, DEPUTY_WITHOUT_MANAGE, MEMBER, MEMBER_WITH_MEMBER_GROUP, CUSTOMER_MEMBER,
        SUPPORTER, GUEST, OUTSIDER, OTHER_TEAM_ADMIN, SYSTEM_ADMIN
    }

    /** 管理経路を許すロール（AC-1・AC-2）。 */
    private static final Set<Role> MANAGERS = EnumSet.of(Role.ADMIN, Role.DEPUTY_WITH_MANAGE);

    /** 非公開チームの軸で観測するロール（AC-5）。 */
    private static final Set<Role> PRIVATE_TEAM_ROLES = EnumSet.of(
            Role.ADMIN, Role.DEPUTY_WITH_MANAGE, Role.DEPUTY_WITHOUT_MANAGE, Role.MEMBER, Role.SUPPORTER, Role.GUEST);

    /** 1 チーム分のフィクスチャ。 */
    record TeamFixture(Long teamId, Long chartId, Long formulaId, Long photoId, Long customerId, Map<Role, Long> users) { }

    /**
     * 管理経路（§1 の #1〜#9）。成功時のステータスは期待値。{@code -1} は認可の先で 2xx を固定できない経路で、
     * 許されるロールでは 401/403/404 でないこと（認可を通ったこと）だけを見る。
     * <ul>
     *   <li>PHOTO_UPLOAD: 外部ストレージ（R2）への書き込みがテスト環境に無い。</li>
     *   <li>PDF: 既存の PDF テンプレート（templates/pdf/chart-record.html）が ChartRecordResponse に無い項目
     *       （customerName 等）を参照しており、認可の後の描画で PDF_001 になる（本件の範囲外の既存不具合。別 CMP で修正）。
     *       暫定として、許されるロールではエラーコードが PDF_001 であることまで固定する（{@link #assertRoute}）。</li>
     * </ul>
     */
    enum Route {
        LIST(200), DETAIL(200), PDF(-1), CUSTOMER_LIST(200), PROGRESS(200), FORMULA_LIST(200), INTAKE_GET(200),
        CREATE(201), UPDATE(200), COPY(201), SHARE(200), PIN(200), DELETE(204), BODY_MARKS(200),
        FORMULA_CREATE(201), FORMULA_UPDATE(200), FORMULA_DELETE(204), INTAKE_PUT(200),
        PHOTO_UPLOAD(-1), PHOTO_DELETE(204);

        final int successStatus;

        Route(int successStatus) {
            this.successStatus = successStatus;
        }
    }

    private TeamFixture publicTeam;
    private TeamFixture privateTeam;
    private Long otherTeamId;
    private Long otherTeamChartId;

    @BeforeEach
    void setUp() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> "https://r2.example.com/signed/" + inv.getArgument(0, String.class));
        given(r2StorageService.download(anyString())).willReturn(new byte[] {1, 2, 3});
        otherTeamId = insertTeam("CHARTMATRIX 他チーム", "PUBLIC");
        Long otherAdmin = insertUser("chartmatrix-other-admin");
        MembershipTestHelper.insertMembership(em, otherAdmin, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdmin, "ADMIN", otherTeamId, null);
        Long sysAdmin = insertUser("chartmatrix-sysadmin");
        MembershipTestHelper.insertUserRole(em, sysAdmin, "SYSTEM_ADMIN", null, null);
        Long outsider = insertUser("chartmatrix-outsider");

        publicTeam = buildTeam("pub", "PUBLIC", otherAdmin, sysAdmin, outsider);
        privateTeam = buildTeam("prv", "MEMBERS_AND_ABOVE", otherAdmin, sysAdmin, outsider);
        otherTeamChartId = persistChart(otherTeamId, otherAdmin, true);

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    static Stream<Arguments> publicTeamMatrix() {
        return Arrays.stream(Role.values()).flatMap(role ->
                Arrays.stream(Route.values()).map(route -> Arguments.of(role, route)));
    }

    static Stream<Arguments> privateTeamMatrix() {
        return PRIVATE_TEAM_ROLES.stream().flatMap(role ->
                Arrays.stream(Route.values()).map(route -> Arguments.of(role, route)));
    }

    @ParameterizedTest(name = "[公開チーム] {0} × {1}")
    @MethodSource("publicTeamMatrix")
    @DisplayName("AC-1〜AC-8・AC-13: 公開チームで、管理経路は ADMIN と MANAGE_CHARTS 付き DEPUTY_ADMIN だけが通り、他は 403 COMMON_002（本文なし）")
    void publicTeam_manageRoutes(Role role, Route route) throws Exception {
        assertRoute(publicTeam, role, route);
    }

    @ParameterizedTest(name = "[非公開チーム] {0} × {1}")
    @MethodSource("privateTeamMatrix")
    @DisplayName("AC-5: 非公開チームでも、管理経路は ADMIN と MANAGE_CHARTS 付き DEPUTY_ADMIN だけが通り、SUPPORTER・GUEST を含む他は 403")
    void privateTeam_manageRoutes(Role role, Route route) throws Exception {
        assertRoute(privateTeam, role, route);
    }

    @Test
    @DisplayName("AC-7: 他チームの ADMIN が自チームの URL にチーム A のカルテ ID を指定すると 404（存在の秘匿）")
    void otherTeamAdmin_ownTeamUrlWithForeignChartId_returns404() throws Exception {
        setAuth(publicTeam.users().get(Role.OTHER_TEAM_ADMIN));
        mockMvc.perform(get("/api/v1/teams/{teamId}/charts/{id}", otherTeamId, publicTeam.chartId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("CHART_001"));
        // 対照: 自チームのカルテは見られる（他チームの ADMIN は自チームでは管理者）。
        mockMvc.perform(get("/api/v1/teams/{teamId}/charts/{id}", otherTeamId, otherTeamChartId))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC-4: MEMBER には、存在しないカルテ ID でも 404 ではなく同じ 403 を返す（有無を漏らさない）")
    void member_missingChartId_returnsSame403() throws Exception {
        setAuth(publicTeam.users().get(Role.MEMBER));
        for (String path : List.of("/api/v1/teams/{teamId}/charts/{id}", "/api/v1/teams/{teamId}/charts/{id}/pdf",
                "/api/v1/teams/{teamId}/charts/{id}/formulas", "/api/v1/teams/{teamId}/charts/{id}/intake-form")) {
            expectForbidden(mockMvc.perform(get(path, publicTeam.teamId(), 999_999_999L)).andReturn());
        }
    }

    @Test
    @DisplayName("追加 AC: 顧客別一覧と経過グラフは、存在しない userId でも他人の userId でも MEMBER には同じ 403")
    void member_customerViews_anyUserId_returnsSame403() throws Exception {
        Long member = publicTeam.users().get(Role.MEMBER);
        setAuth(member);
        for (Long userId : List.of(publicTeam.customerId(), member, 999_999_999L)) {
            expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts/customer/{userId}",
                    publicTeam.teamId(), userId)).andReturn());
            expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts/customer/{userId}/progress",
                    publicTeam.teamId(), userId)).andReturn());
        }
    }

    @Test
    @DisplayName("追加 AC: 管理者かどうかの判定はページング引数の検証より先。不正な page・size でも MEMBER には 403")
    void member_invalidPaging_returns403BeforeValidation() throws Exception {
        setAuth(publicTeam.users().get(Role.MEMBER));
        expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId())
                .param("page", "-1").param("size", "100000")).andReturn());
        expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts/customer/{userId}",
                publicTeam.teamId(), publicTeam.customerId()).param("page", "-1").param("size", "100000")).andReturn());
    }

    /**
     * 軍議検分の追加 AC は「customerUserId が NULL」だが、{@code chart_records.customer_user_id} は NOT NULL
     * （V7.016・B276・Entity の {@code nullable = false}）で NULL の行は作れない。退会後 30 日で利用者の行が物理削除され、
     * 顧客 ID が実在しない利用者を指す状態を「退会済み」として代わりに固定する。
     */
    @Test
    @DisplayName("追加 AC: 顧客が退会済み（利用者の行が無い）のカルテも、管理者の詳細と一覧は 200（顧客名は代替表記）")
    void admin_chartWithWithdrawnCustomer_returns200() throws Exception {
        Long withdrawnCustomerId = 888_888_888L;
        Long orphan = persistChart(publicTeam.teamId(), withdrawnCustomerId, false);
        setAuth(publicTeam.users().get(Role.ADMIN));
        mockMvc.perform(get("/api/v1/teams/{teamId}/charts/{id}", publicTeam.teamId(), orphan))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customerUserId").value(withdrawnCustomerId.intValue()));
        mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId()))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("追加 AC: 削除済みのカルテは管理者にも全経路で 404")
    void admin_deletedChart_returns404() throws Exception {
        ChartRecordEntity entity = chartRecordRepository.findById(publicTeam.chartId()).orElseThrow();
        entity.softDelete();
        chartRecordRepository.saveAndFlush(entity);
        setAuth(publicTeam.users().get(Role.ADMIN));
        for (String path : List.of("/api/v1/teams/{teamId}/charts/{id}", "/api/v1/teams/{teamId}/charts/{id}/pdf",
                "/api/v1/teams/{teamId}/charts/{id}/formulas", "/api/v1/teams/{teamId}/charts/{id}/intake-form")) {
            mockMvc.perform(get(path, publicTeam.teamId(), publicTeam.chartId()))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    @DisplayName("追加 AC: 対象ロール MEMBER の権限グループで MANAGE_CHARTS を持つ MEMBER は 403（権限は DEPUTY_ADMIN のときだけ効く）")
    void memberWithMemberTargetGroup_returns403() throws Exception {
        setAuth(publicTeam.users().get(Role.MEMBER_WITH_MEMBER_GROUP));
        expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId())).andReturn());
    }

    @Test
    @DisplayName("追加 AC: 権限の付け外しの直後に判定が切り替わる（キャッシュで古い判定が残らない）")
    void grantAndRevoke_takeEffectImmediately() throws Exception {
        Long deputy = publicTeam.users().get(Role.DEPUTY_WITHOUT_MANAGE);
        setAuth(deputy);
        expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId())).andReturn());

        MembershipTestHelper.grantTeamDeputyPermission(em, deputy, publicTeam.teamId(), MANAGE_CHARTS);
        em.flush();
        mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId()))
                .andExpect(status().isOk());

        em.createNativeQuery("DELETE FROM user_permission_groups WHERE user_id = :uid")
                .setParameter("uid", deputy).executeUpdate();
        em.flush();
        expectForbidden(mockMvc.perform(get("/api/v1/teams/{teamId}/charts", publicTeam.teamId())).andReturn());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定・リクエスト
    // ═════════════════════════════════════════════════════════════════════

    private void assertRoute(TeamFixture fixture, Role role, Route route) throws Exception {
        setAuth(fixture.users().get(role));
        MvcResult result = mockMvc.perform(request(fixture, route)).andReturn();
        int status = result.getResponse().getStatus();
        if (MANAGERS.contains(role)) {
            if (route == Route.PDF) {
                // 暫定: PDF テンプレート（templates/pdf/chart-record.html）が ChartRecordResponse に無い項目を参照する
                // 既存の不具合で、認可を通った後の描画が必ず PDF_001 になる。認可を通ったこと（＝描画まで進んだこと）を
                // エラーコード PDF_001 で固定し、それ以外の 5xx（認可・取得側の例外）では落ちるようにする。
                // テンプレートの修正は別 CMP で行い、その時点でここを 200 の判定へ戻すこと。
                assertThat(JsonPath.<String>read(result.getResponse().getContentAsString(), "$.error.code"))
                        .as("%s は %s を許される（描画は既存不具合で PDF_001）: status=%d", role, route, status)
                        .isEqualTo("PDF_001");
            } else if (route.successStatus < 0) {
                assertThat(status).as("%s は %s を許される（認可の先で 2xx を固定できない経路のため 401/403/404 でないことだけを見る）",
                        role, route).isNotIn(401, 403, 404);
            } else {
                assertThat(status).as("%s は %s を許される: %s", role, route,
                        result.getResponse().getContentAsString()).isEqualTo(route.successStatus);
            }
        } else {
            expectForbidden(result);
        }
    }

    /** 403 COMMON_002 で、本文（data）を返さないこと（AC-3: コピー・作成・更新・写真追加も本文を返さない）。 */
    private void expectForbidden(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("403 であること: %s", body).isEqualTo(403);
        assertThat(body).contains("COMMON_002");
        assertThat(body).doesNotContain("\"data\"");
        assertThat(body).doesNotContain("CHARTMATRIX 主訴");
    }

    private MockHttpServletRequestBuilder request(TeamFixture f, Route route) throws Exception {
        Long t = f.teamId();
        Long c = f.chartId();
        return switch (route) {
            case LIST -> get("/api/v1/teams/{teamId}/charts", t);
            case DETAIL -> get("/api/v1/teams/{teamId}/charts/{id}", t, c);
            case PDF -> get("/api/v1/teams/{teamId}/charts/{id}/pdf", t, c);
            case CUSTOMER_LIST -> get("/api/v1/teams/{teamId}/charts/customer/{userId}", t, f.customerId());
            case PROGRESS -> get("/api/v1/teams/{teamId}/charts/customer/{userId}/progress", t, f.customerId());
            case FORMULA_LIST -> get("/api/v1/teams/{teamId}/charts/{id}/formulas", t, c);
            case INTAKE_GET -> get("/api/v1/teams/{teamId}/charts/{id}/intake-form", t, c);
            case CREATE -> json(post("/api/v1/teams/{teamId}/charts", t),
                    Map.of("customerUserId", f.customerId(), "visitDate", LocalDate.now().toString()));
            case UPDATE -> json(put("/api/v1/teams/{teamId}/charts/{id}", t, c),
                    Map.of("visitDate", LocalDate.now().toString(), "version", 0L, "chiefComplaint", "更新後"));
            case COPY -> json(post("/api/v1/teams/{teamId}/charts/{id}/copy", t, c), Map.of());
            case SHARE -> json(patch("/api/v1/teams/{teamId}/charts/{id}/share", t, c),
                    Map.of("isSharedToCustomer", true));
            case PIN -> json(patch("/api/v1/teams/{teamId}/charts/{id}/pin", t, c), Map.of("isPinned", true));
            case DELETE -> delete("/api/v1/teams/{teamId}/charts/{id}", t, c);
            case BODY_MARKS -> json(put("/api/v1/teams/{teamId}/charts/{id}/body-marks", t, c), bodyMarksBody());
            case FORMULA_CREATE -> json(post("/api/v1/teams/{teamId}/charts/{id}/formulas", t, c),
                    Map.of("productName", "新カラー剤"));
            case FORMULA_UPDATE -> json(put("/api/v1/teams/{teamId}/charts/formulas/{formulaId}", t, f.formulaId()),
                    Map.of("productName", "更新後カラー剤"));
            case FORMULA_DELETE -> delete("/api/v1/teams/{teamId}/charts/formulas/{formulaId}", t, f.formulaId());
            case INTAKE_PUT -> json(put("/api/v1/teams/{teamId}/charts/{id}/intake-form", t, c),
                    Map.of("formType", "INTAKE", "content", "{\"answers\":[]}"));
            case PHOTO_UPLOAD -> multipart("/api/v1/teams/{teamId}/charts/{id}/photos", t, c)
                    .file(new MockMultipartFile("file", "test.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                    .param("photo_type", "BEFORE");
            case PHOTO_DELETE -> delete("/api/v1/teams/{teamId}/charts/photos/{photoId}", t, f.photoId());
        };
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static Map<String, Object> bodyMarksBody() {
        Map<String, Object> mark = new LinkedHashMap<>();
        mark.put("bodyPart", "FRONT");
        mark.put("xPosition", new BigDecimal("10.00"));
        mark.put("yPosition", new BigDecimal("20.00"));
        mark.put("markType", "PAIN");
        mark.put("severity", 3);
        return Map.of("marks", List.of(mark));
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private TeamFixture buildTeam(String key, String visibility, Long otherAdmin, Long sysAdmin, Long outsider) {
        Long teamId = insertTeam("CHARTMATRIX " + key, visibility);
        Map<Role, Long> users = new java.util.EnumMap<>(Role.class);

        Long admin = insertUser("chartmatrix-" + key + "-admin");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        users.put(Role.ADMIN, admin);

        Long deputyWith = insertUser("chartmatrix-" + key + "-deputy-with");
        MembershipTestHelper.insertMembership(em, deputyWith, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyWith, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyWith, teamId, MANAGE_CHARTS);
        users.put(Role.DEPUTY_WITH_MANAGE, deputyWith);

        Long deputyWithout = insertUser("chartmatrix-" + key + "-deputy-without");
        MembershipTestHelper.insertMembership(em, deputyWithout, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyWithout, "DEPUTY_ADMIN", teamId, null);
        users.put(Role.DEPUTY_WITHOUT_MANAGE, deputyWithout);

        Long member = insertUser("chartmatrix-" + key + "-member");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        users.put(Role.MEMBER, member);

        Long memberWithGroup = insertUser("chartmatrix-" + key + "-member-group");
        MembershipTestHelper.insertMembership(em, memberWithGroup, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        grantMemberTargetGroup(memberWithGroup, teamId);
        users.put(Role.MEMBER_WITH_MEMBER_GROUP, memberWithGroup);

        Long customer = insertUser("chartmatrix-" + key + "-customer");
        MembershipTestHelper.insertMembership(em, customer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        users.put(Role.CUSTOMER_MEMBER, customer);

        Long supporter = insertUser("chartmatrix-" + key + "-supporter");
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        users.put(Role.SUPPORTER, supporter);

        Long guest = insertUser("chartmatrix-" + key + "-guest");
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamId, null);
        users.put(Role.GUEST, guest);

        users.put(Role.OUTSIDER, outsider);
        users.put(Role.OTHER_TEAM_ADMIN, otherAdmin);
        users.put(Role.SYSTEM_ADMIN, sysAdmin);

        // カルテの顧客本人（CUSTOMER_MEMBER）に共有済みのカルテ。本人でも管理経路は 403（AC-13 を含む）。
        Long chartId = persistChart(teamId, customer, true);
        Long formulaId = chartFormulaRepository.save(ChartFormulaEntity.builder()
                .chartRecordId(chartId).productName("CHARTMATRIX カラー剤").build()).getId();
        Long photoId = chartPhotoRepository.save(ChartPhotoEntity.builder()
                .chartRecordId(chartId).photoType("BEFORE").s3Key("charts/test/chartmatrix-" + key + ".jpg")
                .originalFilename("chartmatrix.jpg").fileSizeBytes(1000).contentType("image/jpeg")
                .isSharedToCustomer(true).build()).getId();
        return new TeamFixture(teamId, chartId, formulaId, photoId, customer, users);
    }

    /** 対象ロールが MEMBER の権限グループに MANAGE_CHARTS を入れて付ける（DEPUTY_ADMIN でないので効かない）。 */
    private void grantMemberTargetGroup(Long userId, Long teamId) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :pn, :pn, 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :pn)")
                .setParameter("pn", MANAGE_CHARTS).executeUpdate();
        String groupName = "chartmatrix-member-pg-" + java.util.UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, NULL, 'MEMBER', :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("name", groupName).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = :pn")
                .setParameter("gid", groupId).setParameter("pn", MANAGE_CHARTS).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
    }

    private Long persistChart(Long teamId, Long customerUserId, boolean shared) {
        return chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamId)
                .customerUserId(customerUserId)
                .visitDate(LocalDate.now())
                .chiefComplaint("CHARTMATRIX 主訴")
                .allergyInfo("CHARTMATRIX アレルギー")
                .isSharedToCustomer(shared)
                .build()).getId();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'CHARTMATRIX', 'テスト', 'CHARTMATRIX テスト', 'ACTIVE', "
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

    private Long insertTeam(String name, String visibility) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, "
                                + "CONCAT('c-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
