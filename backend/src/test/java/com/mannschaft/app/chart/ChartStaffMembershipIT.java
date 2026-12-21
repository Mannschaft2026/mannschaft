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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261206-1753: カルテの担当者がチームの管理者として在籍しているかを作成・更新・コピー時に確かめる
 * （実 MySQL + 実 Spring MVC）。
 *
 * <p>カルテの担当者（{@code staffUserId}）は、そのチームに<b>MEMBER 種別で在籍</b>（{@code left_at}・
 * {@code archived_at} が NULL）し、<b>本人が有効</b>（未削除・ACTIVE）で、<b>チームの ADMIN / DEPUTY_ADMIN</b>
 * である利用者に限る（マスター裁可 (f)。MANAGE_CHARTS の有無は問わない。裁可 (a)）。それ以外（他チームの管理者・
 * 存在しない ID・MEMBER・SUPPORTER（明示の ADMIN ロールを持つ人を含む）・GUEST・脱退済み・在籍のアーカイブ・
 * 退会猶予中・凍結・組織だけの ADMIN・在籍の無いロールだけの ADMIN）は 422 {@code CHART_022} で、カルテを保存しない。
 * null は「担当者なし」として通す。</p>
 *
 * <p>更新は送られた担当者が null でなければ、<b>変えていなくても毎回</b>検証し、null（担当者なし）は常に許す
 * （CMP-261207-0105 で裁可 (b) の「変えたときだけ」を改めた。総当たりは {@code ChartStaffMatrixIT}）。</p>
 *
 * <p>判定の順序: 作成は「管理権限（403）→ 顧客（422 CHART_015）→ 担当者（422 CHART_022）→ テンプレート（404）」、
 * 更新は「管理権限（403）→ カルテ（404）→ 担当者（422）」、コピーは「管理権限（403）→ 元カルテ（404）→
 * 顧客（422 CHART_015）→ 担当者（422 CHART_022）」。</p>
 *
 * <p>金型: {@code ChartCustomerMembershipIT}（CMP-261205-2114）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-1753 カルテの担当者の在籍検証（作成・更新・コピー）")
class ChartStaffMembershipIT extends AbstractMySqlIntegrationTest {

    private static final Long MISSING_USER_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChartRecordRepository chartRecordRepository;

    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long admin;
    private Long deputyWithoutPermission;
    private Long operatorMember;
    private Long customer;
    private Long leftCustomer;
    /** 担当者として不正な利用者（表示名 → 利用者 ID）。どれも 422 CHART_022。 */
    private final Map<String, Long> invalidStaff = new LinkedHashMap<>();
    private Long leftAdmin;

    @BeforeEach
    void setUp() {
        teamId = insertTeam("CHARTSTAFF 対象チーム");
        Long otherTeamId = insertTeam("CHARTSTAFF 他チーム");
        Long organizationId = insertOrganization("CHARTSTAFF 組織");
        linkTeamToOrganization(teamId, organizationId);

        admin = insertUser("chartstaff-admin");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);

        // MANAGE_CHARTS を持たない DEPUTY_ADMIN（カルテを操作はできないが、担当者にはなれる。裁可 (a)）
        deputyWithoutPermission = insertUser("chartstaff-deputy");
        MembershipTestHelper.insertMembership(em, deputyWithoutPermission, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyWithoutPermission, "DEPUTY_ADMIN", teamId, null);

        operatorMember = insertUser("chartstaff-operator-member");
        MembershipTestHelper.insertMembership(em, operatorMember, ScopeType.TEAM, teamId, RoleKind.MEMBER);

        customer = insertUser("chartstaff-customer");
        MembershipTestHelper.insertMembership(em, customer, ScopeType.TEAM, teamId, RoleKind.MEMBER);

        leftCustomer = insertUser("chartstaff-left-customer");
        MembershipTestHelper.insertMembership(em, leftCustomer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leaveTeam(leftCustomer);

        Long otherTeamAdmin = insertUser("chartstaff-other-team-admin");
        MembershipTestHelper.insertMembership(em, otherTeamAdmin, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherTeamAdmin, "ADMIN", otherTeamId, null);
        invalidStaff.put("他チームにだけ在籍する ADMIN", otherTeamAdmin);

        invalidStaff.put("存在しない利用者 ID", MISSING_USER_ID);

        Long member = insertUser("chartstaff-member");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        invalidStaff.put("管理ロールの無い MEMBER", member);

        Long supporter = insertUser("chartstaff-supporter");
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        invalidStaff.put("管理ロールの無い SUPPORTER", supporter);

        Long supporterAdmin = insertUser("chartstaff-supporter-admin");
        MembershipTestHelper.insertMembership(em, supporterAdmin, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, supporterAdmin, "ADMIN", teamId, null);
        invalidStaff.put("SUPPORTER 種別で明示の ADMIN ロールを持つ利用者（裁可 (f)）", supporterAdmin);

        Long guest = insertUser("chartstaff-guest");
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamId, null);
        invalidStaff.put("GUEST", guest);

        leftAdmin = insertUser("chartstaff-left-admin");
        MembershipTestHelper.insertMembership(em, leftAdmin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, leftAdmin, "ADMIN", teamId, null);
        leaveTeam(leftAdmin);
        invalidStaff.put("脱退済みの ADMIN（user_roles は残る）", leftAdmin);

        Long archivedMembershipAdmin = insertUser("chartstaff-archived-membership-admin");
        MembershipTestHelper.insertMembership(em, archivedMembershipAdmin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, archivedMembershipAdmin, "ADMIN", teamId, null);
        em.createNativeQuery("UPDATE memberships SET archived_at = UTC_TIMESTAMP(), archive_reason = 'RELOCATED', "
                        + "archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) "
                        + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid")
                .setParameter("uid", archivedMembershipAdmin).setParameter("tid", teamId).executeUpdate();
        invalidStaff.put("在籍がアーカイブされた ADMIN", archivedMembershipAdmin);

        // 退会猶予中: 退会の受付で users.deleted_at が入るが、memberships・user_roles は閉じない。
        Long withdrawingAdmin = insertUser("chartstaff-withdrawing-admin");
        MembershipTestHelper.insertMembership(em, withdrawingAdmin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, withdrawingAdmin, "ADMIN", teamId, null);
        updateUser(withdrawingAdmin, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");
        invalidStaff.put("退会猶予中の ADMIN", withdrawingAdmin);

        Long frozenAdmin = insertUser("chartstaff-frozen-admin");
        MembershipTestHelper.insertMembership(em, frozenAdmin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, frozenAdmin, "ADMIN", teamId, null);
        updateUser(frozenAdmin, "UPDATE users SET status = 'FROZEN' WHERE id = :uid");
        invalidStaff.put("凍結中の ADMIN", frozenAdmin);

        // 組織だけの ADMIN: 対象チームの親組織に在籍し組織の ADMIN だが、チームには在籍もロールも無い
        Long orgOnlyAdmin = insertUser("chartstaff-org-only-admin");
        MembershipTestHelper.insertMembership(em, orgOnlyAdmin, ScopeType.ORGANIZATION, organizationId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgOnlyAdmin, "ADMIN", null, organizationId);
        invalidStaff.put("組織だけの ADMIN", orgOnlyAdmin);

        // 在籍の無いロールだけの ADMIN: user_roles にチームの ADMIN があるが、memberships の行が無い
        Long roleOnlyAdmin = insertUser("chartstaff-role-only-admin");
        MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", teamId, null);
        invalidStaff.put("在籍の無いロールだけの ADMIN", roleOnlyAdmin);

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
    @DisplayName("AC1: MEMBER 種別で在籍する ADMIN を担当者にした作成は 201")
    void create_admin_201() throws Exception {
        assertCreated(admin);
    }

    @Test
    @DisplayName("AC2: MANAGE_CHARTS の無い DEPUTY_ADMIN も担当者にできる（作成は 201。裁可 (a)）")
    void create_deputyWithoutPermission_201() throws Exception {
        assertCreated(deputyWithoutPermission);
    }

    @Test
    @DisplayName("AC3: 担当者 null（担当者なし）の作成は 201")
    void create_nullStaff_201() throws Exception {
        assertCreated(null);
    }

    @Test
    @DisplayName("回帰: SUPPORTER で在籍して脱退し、MEMBER で再加入した ADMIN を担当者にした作成は 201（脱退済みの SUPPORTER 行は数えない）")
    void create_rejoinedAsMemberAfterSupporter_201() throws Exception {
        Long rejoined = insertUser("chartstaff-rejoined-admin");
        MembershipTestHelper.insertMembership(em, rejoined, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        leaveTeam(rejoined);
        // 履歴の一意制約（user_id, scope_type, scope_id, joined_at）に触れないよう、脱退した行の加入日時を過去へずらす
        em.createNativeQuery("UPDATE memberships SET joined_at = DATE_SUB(joined_at, INTERVAL 30 DAY), "
                        + "left_at = DATE_SUB(left_at, INTERVAL 1 DAY) "
                        + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid")
                .setParameter("uid", rejoined).setParameter("tid", teamId).executeUpdate();
        MembershipTestHelper.insertMembership(em, rejoined, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, rejoined, "ADMIN", teamId, null);
        em.flush();
        em.clear();

        assertCreated(rejoined);
    }

    @Test
    @DisplayName("AC4・AC5: 他チームの管理者・存在しない ID・MEMBER・SUPPORTER・GUEST・脱退・アーカイブ・退会猶予・凍結・"
            + "組織だけの ADMIN・在籍の無い ADMIN を担当者にした作成は、どれも 422 CHART_022 で行が増えない")
    void create_invalidStaff_422() throws Exception {
        setAuth(admin);
        for (Map.Entry<String, Long> entry : invalidStaff.entrySet()) {
            long before = chartCount();
            MvcResult result = mockMvc.perform(create(customer, entry.getValue(), null)).andReturn();
            expectStaffNotInTeam(result, entry.getKey());
            assertThat(chartCount()).as("422 のとき行が増えない: %s", entry.getKey()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("AC10: 作成で顧客と担当者が両方とも不正なら、顧客の 422 CHART_015 が先")
    void create_customerAndStaffInvalid_customerFirst() throws Exception {
        setAuth(admin);
        MvcResult result = mockMvc.perform(create(leftCustomer, leftAdmin, null)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(422);
        assertThat(JsonPath.<String>read(body(result), "$.error.code")).isEqualTo("CHART_015");
    }

    @Test
    @DisplayName("順序: 作成は担当者の検証がテンプレートの 404 より先（不正な担当者＋存在しないテンプレートは 422）")
    void create_staffCheckBeforeTemplate() throws Exception {
        setAuth(admin);
        MvcResult result = mockMvc.perform(create(customer, leftAdmin, 999_999_999L)).andReturn();
        expectStaffNotInTeam(result, "存在しないテンプレート");

        // 対照: 担当者が正しければ、存在しないテンプレートは 404 CHART_006
        MvcResult notFound = mockMvc.perform(create(customer, admin, 999_999_999L)).andReturn();
        assertThat(notFound.getResponse().getStatus()).as(body(notFound)).isEqualTo(404);
        assertThat(JsonPath.<String>read(body(notFound), "$.error.code")).isEqualTo("CHART_006");
    }

    @Test
    @DisplayName("AC9: 管理権限の無い操作者は、担当者が不正でも 422 より先に 403 COMMON_002")
    void create_withoutManage_403First() throws Exception {
        setAuth(operatorMember);
        long before = chartCount();
        MvcResult result = mockMvc.perform(create(customer, leftAdmin, null)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(body(result)).contains("COMMON_002");
        assertThat(chartCount()).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 更新
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1・AC2: 更新で担当者を ADMIN・MANAGE_CHARTS の無い DEPUTY_ADMIN に変えると 200")
    void update_changeToAdminOrDeputy_200() throws Exception {
        for (Long staff : List.of(admin, deputyWithoutPermission)) {
            Long chartId = persistChart(customer, null);
            setAuth(admin);
            MvcResult result = mockMvc.perform(update(chartId, staff, true)).andReturn();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
            assertThat(staffOf(chartId)).isEqualTo(staff);
        }
    }

    @Test
    @DisplayName("AC4・AC5・AC6: 更新で担当者を不正な人に変えると 422 CHART_022 で、担当者も本文も変わらない")
    void update_changeToInvalid_422_unchanged() throws Exception {
        setAuth(admin);
        for (Map.Entry<String, Long> entry : invalidStaff.entrySet()) {
            Long chartId = persistChart(customer, admin);
            MvcResult result = mockMvc.perform(update(chartId, entry.getValue(), true)).andReturn();
            expectStaffNotInTeam(result, entry.getKey());
            em.clear();
            ChartRecordEntity after = chartRecordRepository.findById(chartId).orElseThrow();
            assertThat(after.getStaffUserId()).as(entry.getKey()).isEqualTo(admin);
            assertThat(after.getChiefComplaint()).as(entry.getKey()).isEqualTo("CHARTSTAFF 主訴");
        }
    }

    @Test
    @DisplayName("AC7（CMP-261207-0105 で改訂）: 更新で担当者を変えずに送っても、その担当者が今は脱退済みなら 422 CHART_022 で行は変わらない")
    void update_unchangedLeftStaff_422() throws Exception {
        Long chartId = persistChart(customer, leftAdmin);
        setAuth(admin);
        MvcResult result = mockMvc.perform(update(chartId, leftAdmin, true)).andReturn();
        expectStaffNotInTeam(result, "変えずに送った脱退済みの担当者");
        em.clear();
        ChartRecordEntity after = chartRecordRepository.findById(chartId).orElseThrow();
        assertThat(after.getStaffUserId()).isEqualTo(leftAdmin);
        assertThat(after.getChiefComplaint()).isEqualTo("CHARTSTAFF 主訴");
    }

    @Test
    @DisplayName("CMP-261207-0105: 更新で担当者を変えずに送り、その担当者が今も管理者として在籍していれば 200")
    void update_unchangedValidStaff_200() throws Exception {
        Long chartId = persistChart(customer, admin);
        setAuth(admin);
        MvcResult result = mockMvc.perform(update(chartId, admin, true)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(staffOf(chartId)).isEqualTo(admin);
    }

    @Test
    @DisplayName("AC8: 更新で担当者を null（担当者なし）にできる")
    void update_toNull_200() throws Exception {
        Long chartId = persistChart(customer, admin);
        setAuth(admin);
        MvcResult result = mockMvc.perform(update(chartId, null, true)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(staffOf(chartId)).isNull();
    }

    @Test
    @DisplayName("回帰: 更新で staffUserId を送らなければ担当者は消える（null への変更として検証しない）")
    void update_omitStaff_cleared() throws Exception {
        Long chartId = persistChart(customer, leftAdmin);
        setAuth(admin);
        MvcResult result = mockMvc.perform(update(chartId, null, false)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(staffOf(chartId)).isNull();
    }

    @Test
    @DisplayName("AC9: 管理権限の無い操作者は、担当者が不正でも 403 COMMON_002 が先で、担当者は変わらない")
    void update_withoutManage_403First() throws Exception {
        Long chartId = persistChart(customer, admin);
        setAuth(operatorMember);
        MvcResult result = mockMvc.perform(update(chartId, leftAdmin, true)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(body(result)).contains("COMMON_002");
        assertThat(staffOf(chartId)).isEqualTo(admin);
    }

    @Test
    @DisplayName("順序: 更新はカルテの 404 が担当者の検証より先（存在しないカルテ ID は 404 CHART_001）")
    void update_missingChart_404First() throws Exception {
        setAuth(admin);
        MvcResult result = mockMvc.perform(update(999_999_999L, leftAdmin, true)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(404);
        assertThat(JsonPath.<String>read(body(result), "$.error.code")).isEqualTo("CHART_001");
    }

    // ═════════════════════════════════════════════════════════════════════
    // コピー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1・AC2・AC3: コピーで担当者に ADMIN・MANAGE_CHARTS の無い DEPUTY_ADMIN・null を指定すると 201")
    void copy_validStaff_201() throws Exception {
        Long source = persistChart(customer, leftAdmin);
        setAuth(admin);
        for (Long staff : java.util.Arrays.asList(admin, deputyWithoutPermission, null)) {
            MvcResult result = mockMvc.perform(copy(source, staff)).andReturn();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
            Object actual = JsonPath.read(body(result), "$.data.staffUserId");
            assertThat(actual == null ? null : ((Number) actual).longValue()).isEqualTo(staff);
        }
    }

    @Test
    @DisplayName("AC4・AC5・AC6: コピーで不正な担当者を指定すると 422 CHART_022 で、行が増えない")
    void copy_invalidStaff_422() throws Exception {
        Long source = persistChart(customer, admin);
        setAuth(admin);
        for (Map.Entry<String, Long> entry : invalidStaff.entrySet()) {
            long before = chartCount();
            MvcResult result = mockMvc.perform(copy(source, entry.getValue())).andReturn();
            expectStaffNotInTeam(result, entry.getKey());
            assertThat(chartCount()).as("422 のとき行が増えない: %s", entry.getKey()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("順序: コピーで元の顧客と担当者が両方とも不正なら、顧客の 422 CHART_015 が先")
    void copy_customerAndStaffInvalid_customerFirst() throws Exception {
        Long source = persistChart(leftCustomer, null);
        setAuth(admin);
        MvcResult result = mockMvc.perform(copy(source, leftAdmin)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(422);
        assertThat(JsonPath.<String>read(body(result), "$.error.code")).isEqualTo("CHART_015");
    }

    @Test
    @DisplayName("AC9: 管理権限の無い操作者は、担当者が不正でも 403 COMMON_002 が先")
    void copy_withoutManage_403First() throws Exception {
        Long source = persistChart(customer, null);
        setAuth(operatorMember);
        long before = chartCount();
        MvcResult result = mockMvc.perform(copy(source, leftAdmin)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
        assertThat(body(result)).contains("COMMON_002");
        assertThat(chartCount()).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定・リクエスト
    // ═════════════════════════════════════════════════════════════════════

    private void assertCreated(Long staffUserId) throws Exception {
        setAuth(admin);
        long before = chartCount();
        MvcResult result = mockMvc.perform(create(customer, staffUserId, null)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        Object actual = JsonPath.read(body(result), "$.data.staffUserId");
        assertThat(actual == null ? null : ((Number) actual).longValue()).isEqualTo(staffUserId);
        assertThat(chartCount()).isEqualTo(before + 1);
    }

    /** 422 CHART_022 で本文（data）を返さない。存在の有無で応答を変えないよう、どの理由でも同じコード。 */
    private void expectStaffNotInTeam(MvcResult result, String label) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as("422 であること（%s）: %s", label, body).isEqualTo(422);
        assertThat(JsonPath.<String>read(body, "$.error.code")).as(label).isEqualTo("CHART_022");
        assertThat(body).as(label).doesNotContain("\"data\"");
    }

    private MockHttpServletRequestBuilder create(Long customerUserId, Long staffUserId, Long templateId)
            throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("customerUserId", customerUserId);
        req.put("staffUserId", staffUserId);
        req.put("visitDate", LocalDate.now().toString());
        req.put("chiefComplaint", "CHARTSTAFF 主訴");
        if (templateId != null) {
            req.put("templateId", templateId);
        }
        return json(post("/api/v1/teams/{teamId}/charts", teamId), req);
    }

    private MockHttpServletRequestBuilder update(Long chartId, Long staffUserId, boolean sendStaff) throws Exception {
        Map<String, Object> req = new HashMap<>();
        if (sendStaff) {
            req.put("staffUserId", staffUserId);
        }
        req.put("visitDate", LocalDate.now().toString());
        req.put("version", 0L);
        req.put("chiefComplaint", "CHARTSTAFF 更新後");
        return json(put("/api/v1/teams/{teamId}/charts/{id}", teamId, chartId), req);
    }

    private MockHttpServletRequestBuilder copy(Long chartId, Long staffUserId) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("staffUserId", staffUserId);
        return json(post("/api/v1/teams/{teamId}/charts/{id}/copy", teamId, chartId), req);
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

    private Long staffOf(Long chartId) {
        em.flush();
        em.clear();
        return chartRecordRepository.findById(chartId).orElseThrow().getStaffUserId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long persistChart(Long customerUserId, Long staffUserId) {
        Long id = chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamId)
                .customerUserId(customerUserId)
                .staffUserId(staffUserId)
                .visitDate(LocalDate.now())
                .chiefComplaint("CHARTSTAFF 主訴")
                .allergyInfo("CHARTSTAFF アレルギー")
                .isSharedToCustomer(false)
                .build()).getId();
        em.flush();
        return id;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void leaveTeam(Long userId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :uid AND scope_type = 'TEAM' AND scope_id = :tid")
                .setParameter("uid", userId).setParameter("tid", teamId).executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'CHARTSTAFF', 'テスト', 'CHARTSTAFF テスト', 'ACTIVE', "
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

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void linkTeamToOrganization(Long teamIdToLink, Long organizationId) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:teamId, :orgId, 'ACTIVE', NOW(), NOW())")
                .setParameter("teamId", teamIdToLink)
                .setParameter("orgId", organizationId)
                .executeUpdate();
    }
}
