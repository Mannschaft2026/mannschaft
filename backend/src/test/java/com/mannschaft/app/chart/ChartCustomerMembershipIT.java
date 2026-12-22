package com.mannschaft.app.chart;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261205-2114: カルテの顧客がチームに在籍しているかを作成・コピー時に確かめる（実 MySQL + 実 Spring MVC）。
 *
 * <p>カルテの顧客（{@code customerUserId}）は、そのチームに<b>正式メンバーとして在籍し、かつ本人が有効</b>
 * （未削除・ACTIVE）な利用者に限る。それ以外（他チームのみ・無所属・存在しない ID・SUPPORTER・GUEST・脱退済み・
 * 在籍のアーカイブ・退会猶予中・凍結・アーカイブ済み）は 422 {@code CHART_015} で、カルテを保存しない
 * （存在しない ID も 404 にせず 422 に揃え、利用者の有無を漏らさない。マスター裁可 (b)）。</p>
 *
 * <p>判定の順序: 作成は「管理権限（403）→ 顧客（422）→ テンプレート（404）」、コピーは
 * 「管理権限（403）→ 元カルテ（404）→ 元カルテの顧客（422）」。</p>
 *
 * <p>金型: {@code ChartRoleMatrixIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 手動 SecurityContext）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261205-2114 カルテの顧客の在籍検証（作成・コピー）")
class ChartCustomerMembershipIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_CHARTS = "MANAGE_CHARTS";
    private static final Long MISSING_USER_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChartRecordRepository chartRecordRepository;

    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long admin;
    private Long deputy;
    private Long operatorMember;
    private Long member;
    private Long otherTeamOnly;
    private Long unaffiliated;
    private Long supporter;
    private Long guest;
    private Long left;
    private Long archivedMembership;
    private Long withdrawing;
    private Long frozen;
    private Long archivedUser;

    @BeforeEach
    void setUp() {
        teamId = insertTeam("CHARTCUST 対象チーム");
        otherTeamId = insertTeam("CHARTCUST 他チーム");

        admin = insertUser("chartcust-admin");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);

        deputy = insertUser("chartcust-deputy");
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, deputy, teamId, MANAGE_CHARTS);

        operatorMember = insertUser("chartcust-operator-member");
        MembershipTestHelper.insertMembership(em, operatorMember, ScopeType.TEAM, teamId, RoleKind.MEMBER);

        member = insertUser("chartcust-member");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);

        otherTeamOnly = insertUser("chartcust-other-team-only");
        MembershipTestHelper.insertMembership(em, otherTeamOnly, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);

        unaffiliated = insertUser("chartcust-unaffiliated");

        supporter = insertUser("chartcust-supporter");
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);

        guest = insertUser("chartcust-guest");
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamId, null);

        left = insertUser("chartcust-left");
        MembershipTestHelper.insertMembership(em, left, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :tid")
                .setParameter("uid", left).setParameter("tid", teamId).executeUpdate();

        archivedMembership = insertUser("chartcust-archived-membership");
        MembershipTestHelper.insertMembership(em, archivedMembership, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET archived_at = UTC_TIMESTAMP(), archive_reason = 'RELOCATED', "
                        + "archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) "
                        + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid")
                .setParameter("uid", archivedMembership).setParameter("tid", teamId).executeUpdate();

        // 退会猶予中: 退会の受付で users.deleted_at が入るが、memberships は閉じない（在籍行は残る）。
        withdrawing = insertUser("chartcust-withdrawing");
        MembershipTestHelper.insertMembership(em, withdrawing, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        updateUser(withdrawing, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");

        frozen = insertUser("chartcust-frozen");
        MembershipTestHelper.insertMembership(em, frozen, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        updateUser(frozen, "UPDATE users SET status = 'FROZEN' WHERE id = :uid");

        archivedUser = insertUser("chartcust-archived-user");
        MembershipTestHelper.insertMembership(em, archivedUser, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        updateUser(archivedUser, "UPDATE users SET status = 'ARCHIVED', archived_at = NOW() WHERE id = :uid");

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 作成
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: 在籍中の MEMBER を顧客にした作成は 201")
    void create_activeMember_201() throws Exception {
        setAuth(admin);
        MvcResult result = mockMvc.perform(create(member, null)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        assertThat(JsonPath.<Integer>read(body(result), "$.data.customerUserId")).isEqualTo(member.intValue());
    }

    @Test
    @DisplayName("AC2: 他チームにだけ在籍する利用者を顧客にした作成は 422 CHART_015 で、行が増えない")
    void create_otherTeamOnly_422() throws Exception {
        assertCreateRejected(otherTeamOnly);
    }

    @Test
    @DisplayName("AC3: どこにも在籍しない利用者を顧客にした作成は 422 CHART_015")
    void create_unaffiliated_422() throws Exception {
        assertCreateRejected(unaffiliated);
    }

    @Test
    @DisplayName("AC4: 存在しない利用者 ID を顧客にした作成は 404 でなく 422 CHART_015（有無を漏らさない）")
    void create_missingUser_422() throws Exception {
        assertCreateRejected(MISSING_USER_ID);
    }

    @Test
    @DisplayName("AC5: 当チームの SUPPORTER を顧客にした作成は 422 CHART_015")
    void create_supporter_422() throws Exception {
        assertCreateRejected(supporter);
    }

    @Test
    @DisplayName("AC5: 当チームの GUEST を顧客にした作成は 422 CHART_015")
    void create_guest_422() throws Exception {
        assertCreateRejected(guest);
    }

    @Test
    @DisplayName("AC6: 脱退済み（left_at あり）の利用者を顧客にした作成は 422 CHART_015")
    void create_left_422() throws Exception {
        assertCreateRejected(left);
    }

    @Test
    @DisplayName("裁可(e): 在籍がアーカイブされた利用者を顧客にした作成は 422 CHART_015")
    void create_archivedMembership_422() throws Exception {
        assertCreateRejected(archivedMembership);
    }

    @Test
    @DisplayName("裁可(e): 退会猶予中（users.deleted_at あり・在籍行は残る）の利用者を顧客にした作成は 422 CHART_015")
    void create_withdrawing_422() throws Exception {
        assertCreateRejected(withdrawing);
    }

    @Test
    @DisplayName("裁可(e): 凍結中（status=FROZEN）の利用者を顧客にした作成は 422 CHART_015")
    void create_frozen_422() throws Exception {
        assertCreateRejected(frozen);
    }

    @Test
    @DisplayName("裁可(e): アーカイブ済み（status=ARCHIVED）の利用者を顧客にした作成は 422 CHART_015")
    void create_archivedUser_422() throws Exception {
        assertCreateRejected(archivedUser);
    }

    @Test
    @DisplayName("AC7: MEMBER として在籍する ADMIN 自身・MANAGE_CHARTS 付き DEPUTY_ADMIN 自身を顧客にした作成は 201")
    void create_selfAsAdminOrDeputy_201() throws Exception {
        for (Long self : List.of(admin, deputy)) {
            setAuth(self);
            MvcResult result = mockMvc.perform(create(self, null)).andReturn();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        }
    }

    @Test
    @DisplayName("AC10: 管理権限の無い操作者は、顧客がチーム外でも 422 より先に 403 COMMON_002")
    void create_withoutManage_403First() throws Exception {
        setAuth(operatorMember);
        long before = chartCount();
        MvcResult result = mockMvc.perform(create(otherTeamOnly, null)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(body(result)).contains("COMMON_002");
        assertThat(chartCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("順序: 作成は顧客の検証がテンプレートの 404 より先（チーム外の顧客＋存在しないテンプレートは 422）")
    void create_customerCheckBeforeTemplate() throws Exception {
        setAuth(admin);
        MvcResult rejected = mockMvc.perform(create(otherTeamOnly, 999_999_999L)).andReturn();
        assertThat(rejected.getResponse().getStatus()).as(body(rejected)).isEqualTo(422);
        assertThat(JsonPath.<String>read(body(rejected), "$.error.code")).isEqualTo("CHART_015");

        // 対照: 顧客が在籍していれば、存在しないテンプレートは 404 CHART_006
        MvcResult notFound = mockMvc.perform(create(member, 999_999_999L)).andReturn();
        assertThat(notFound.getResponse().getStatus()).as(body(notFound)).isEqualTo(404);
        assertThat(JsonPath.<String>read(body(notFound), "$.error.code")).isEqualTo("CHART_006");
    }

    // ═════════════════════════════════════════════════════════════════════
    // コピー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC8: 元カルテの顧客が在籍中ならコピーは 201")
    void copy_activeMember_201() throws Exception {
        Long source = persistChart(member);
        setAuth(admin);
        MvcResult result = mockMvc.perform(copy(source)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        assertThat(JsonPath.<Integer>read(body(result), "$.data.customerUserId")).isEqualTo(member.intValue());
    }

    @Test
    @DisplayName("AC8・裁可(c): 元カルテの顧客が現在チーム外（脱退済み）ならコピーは 422 CHART_015 で、行が増えない")
    void copy_customerLeft_422() throws Exception {
        assertCopyRejected(persistChart(left));
    }

    @Test
    @DisplayName("裁可(c): 元カルテの顧客が他チームにだけ在籍・退会猶予中・凍結ならコピーは 422 CHART_015")
    void copy_customerOutOfTeamOrInactive_422() throws Exception {
        for (Long customer : List.of(otherTeamOnly, withdrawing, frozen)) {
            assertCopyRejected(persistChart(customer));
        }
    }

    /**
     * 軍議検分の追加 AC は「元カルテの顧客が NULL（匿名化済み）」だが、{@code chart_records.customer_user_id} は
     * NOT NULL（V7.016・Entity の {@code nullable = false}）で NULL の行は作れない（NULL 自体の判定は単体テストで固定）。
     * 退会後 30 日で利用者の行が物理削除され、顧客 ID が実在しない利用者を指す状態で代わりに固定する。
     */
    @Test
    @DisplayName("裁可(c): 元カルテの顧客が物理削除済み（実在しない利用者 ID）ならコピーは 422 CHART_015")
    void copy_customerPurged_422() throws Exception {
        assertCopyRejected(persistChart(MISSING_USER_ID));
    }

    @Test
    @DisplayName("AC10: 管理権限の無い操作者は、元の顧客がチーム外でも 403 COMMON_002 が先")
    void copy_withoutManage_403First() throws Exception {
        Long source = persistChart(left);
        setAuth(operatorMember);
        long before = chartCount();
        MvcResult result = mockMvc.perform(copy(source)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(body(result)).contains("COMMON_002");
        assertThat(chartCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("順序: コピーは元カルテの 404 が顧客の検証より先（存在しないカルテ ID は 404 CHART_001）")
    void copy_missingSource_404First() throws Exception {
        setAuth(admin);
        MvcResult result = mockMvc.perform(copy(999_999_999L)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(404);
        assertThat(JsonPath.<String>read(body(result), "$.error.code")).isEqualTo("CHART_001");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 更新（回帰）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC11: 更新の本文に customerUserId を入れても顧客は変わらない（回帰）")
    void update_cannotChangeCustomer() throws Exception {
        Long chartId = persistChart(member);
        setAuth(admin);
        Map<String, Object> req = new HashMap<>();
        req.put("customerUserId", otherTeamOnly);
        req.put("visitDate", LocalDate.now().toString());
        req.put("version", 0L);
        req.put("chiefComplaint", "更新後");
        MvcResult result = mockMvc.perform(json(put("/api/v1/teams/{teamId}/charts/{id}", teamId, chartId), req))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        em.clear();
        assertThat(chartRecordRepository.findById(chartId).orElseThrow().getCustomerUserId()).isEqualTo(member);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定・リクエスト
    // ═════════════════════════════════════════════════════════════════════

    /** AC9: 422 CHART_015 で本文（data）を返さず、chart_records の行が増えない。 */
    private void assertCreateRejected(Long customerUserId) throws Exception {
        setAuth(admin);
        long before = chartCount();
        MvcResult result = mockMvc.perform(create(customerUserId, null)).andReturn();
        expectCustomerNotInTeam(result);
        assertThat(chartCount()).as("422 のとき行が増えない").isEqualTo(before);
    }

    private void assertCopyRejected(Long sourceChartId) throws Exception {
        setAuth(admin);
        long before = chartCount();
        MvcResult result = mockMvc.perform(copy(sourceChartId)).andReturn();
        expectCustomerNotInTeam(result);
        assertThat(chartCount()).as("422 のとき行が増えない").isEqualTo(before);
    }

    private void expectCustomerNotInTeam(MvcResult result) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as("422 であること: %s", body).isEqualTo(422);
        assertThat(JsonPath.<String>read(body, "$.error.code")).isEqualTo("CHART_015");
        assertThat(body).doesNotContain("\"data\"");
    }

    private MockHttpServletRequestBuilder create(Long customerUserId, Long templateId) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("customerUserId", customerUserId);
        req.put("visitDate", LocalDate.now().toString());
        req.put("chiefComplaint", "CHARTCUST 主訴");
        if (templateId != null) {
            req.put("templateId", templateId);
        }
        return json(post("/api/v1/teams/{teamId}/charts", teamId), req);
    }

    private MockHttpServletRequestBuilder copy(Long chartId) throws Exception {
        return json(post("/api/v1/teams/{teamId}/charts/{id}/copy", teamId, chartId), Map.of());
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private long chartCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM chart_records WHERE team_id = :tid")
                .setParameter("tid", teamId).getSingleResult()).longValue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long persistChart(Long customerUserId) {
        Long id = chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamId)
                .customerUserId(customerUserId)
                .visitDate(LocalDate.now())
                .chiefComplaint("CHARTCUST 主訴")
                .allergyInfo("CHARTCUST アレルギー")
                .isSharedToCustomer(false)
                .build()).getId();
        em.flush();
        return id;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void updateUser(Long userId, String sql) {
        em.createNativeQuery(sql).setParameter("uid", userId).executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'CHARTCUST', 'テスト', 'CHARTCUST テスト', 'ACTIVE', "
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
                                + "CONCAT('c-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
