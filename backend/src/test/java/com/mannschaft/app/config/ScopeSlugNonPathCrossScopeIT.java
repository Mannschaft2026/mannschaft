package com.mannschaft.app.config;

import com.mannschaft.app.support.test.MembershipTestHelper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

/**
 * 越境 IT（試練 / red 先行。CMP-261126-1100 AC1・AC3・AC5）: クエリ・種類が変数のパスへ渡した slug が
 * 同名チーム（＝別組織と同じ数値 ID）へ解決され、別組織のデータに届く・書き込まれる欠陥の固定。
 *
 * <h3>越境の再現配置（OrganizationAdvertiserQuerySlugCrossScopeIT と同じ型）</h3>
 * <ul>
 *   <li>組織 A: slug = {@code SHARED_SLUG}。利用者 admin は ADMIN。</li>
 *   <li>組織 B: id = X（明示採番）。admin は ADMIN（権限検査は通ってしまう配置）。</li>
 *   <li>チーム T: id = X（組織 B と同じ数値）、slug = {@code SHARED_SLUG}（組織 A と同名）。</li>
 * </ul>
 * <p>現行の {@code ScopeSlugIdConverter} はクエリ {@code scopeId}・{@code scope_id}・{@code organization_id} や
 * {@code /scopes/{scopeType}/{scopeId}} の slug を URI 値一致で探し、見つからない／直前が {@code ORGANIZATION} 等なら
 * TEAM として解決する（= X = 組織 B）。許可リスト化後は、これらはすべて数値のみで非数値は 400 COMMON_001。
 * 型変換の段階で落ちるため、業務処理に届かず DB も不変であることを確かめる。</p>
 *
 * <p>数値 ID の対照は組織 A（ADMIN の user_roles と MEMBER の memberships を持つ）で 200 を確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("クエリ・種類が変数のパスの slug 越境（CMP-261126-1100 AC5）")
class ScopeSlugNonPathCrossScopeIT extends AbstractMySqlIntegrationTest {

    private static final String SHARED_SLUG = "cmp1100-shared-slug";

    /** 書込系エンドポイントが触りうる表。400 の前後で行数が変わらないことを確かめる。 */
    private static final List<String> WATCHED_TABLES = List.of(
            "receipts", "recruitment_penalty_settings", "recruitment_no_show_records", "repair_plan_items",
            "user_roles", "activity_results");

    @Autowired
    private MockMvc mockMvc;

    @PersistenceContext
    private EntityManager em;

    private Long orgAId;
    private Long orgBId;
    private Long adminId;
    private Long adminRoleId;

    @BeforeEach
    void setUp() {
        insertRole("ADMIN", "管理者", 2, false);
        adminRoleId = roleId("ADMIN");
        adminId = insertUser("cmp1100-admin@example.com");

        orgAId = insertOrganization(null, "CMP1100 組織A", SHARED_SLUG);
        long sharedNumericId = nextFreeSharedId();
        orgBId = insertOrganization(sharedNumericId, "CMP1100 組織B", "cmp1100-org-b");
        Long teamTId = insertTeam(sharedNumericId, "CMP1100 チームT", SHARED_SLUG);
        assertThat(teamTId).isEqualTo(orgBId);

        insertUserRole(adminId, adminRoleId, orgAId);
        insertUserRole(adminId, adminRoleId, orgBId);
        // 活動記録一覧の認可（ActivityScopeAccessGuard.checkMembership → DefaultAccessControlService.isMember）は
        // user_roles ではなく memberships（left_at IS NULL の在籍行）を見る。数値 ID の正常系を 200 で確かめるため、
        // 組織 A にだけ在籍を置く（越境の否定ケースは型変換で 400 になり認可まで届かないので影響しない）。
        insertMembership(adminId, "ORGANIZATION", orgAId);

        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    // ═════════════════════════════════════════════════════════════════════
    // クエリ（@RequestParam）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    void 管理者ダッシュボード_クエリscopeIdに同名slug_400_COMMON_001() throws Exception {
        assertRejectedWithoutWrite(get("/api/v1/admin/dashboard")
                .param("scopeType", "ORGANIZATION").param("scopeId", SHARED_SLUG));
    }

    @Test
    void 管理者ダッシュボード_ロール変更_クエリscopeIdに同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(patch("/api/v1/admin/dashboard/users/" + adminId + "/role")
                .param("scopeType", "ORGANIZATION").param("scopeId", SHARED_SLUG)
                .param("roleId", String.valueOf(adminRoleId)));
    }

    @Test
    void 管理者ダッシュボード_数値IDは型変換で400にならない() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/admin/dashboard")
                .param("scopeType", "ORGANIZATION").param("scopeId", orgAId.toString())).andReturn();
        assertThat(result.getResponse().getStatus()).as("数値 ID の正常系は 200（ADMIN 権限のある組織 A）").isEqualTo(200);
    }

    @Test
    void 活動記録一覧_クエリscope_idに同名slug_400_COMMON_001() throws Exception {
        assertRejectedWithoutWrite(get("/api/v1/activities")
                .param("scope_type", "ORGANIZATION").param("scope_id", SHARED_SLUG));
    }

    @Test
    void 活動記録下書き作成_クエリscope_idに同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(post("/api/v1/activities/draft")
                .param("scope_type", "ORGANIZATION").param("scope_id", SHARED_SLUG)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"越境\",\"activityDate\":\"2026-12-01\"}"));
    }

    @Test
    void 活動記録一覧_数値IDは型変換で400にならない() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/activities")
                .param("scope_type", "ORGANIZATION").param("scope_id", orgAId.toString())).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("数値 ID の正常系は 200（組織 A に在籍する利用者。型変換を通り認可も通る）").isEqualTo(200);
    }

    @Test
    void 領収書発行_クエリscopeIdに同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(post("/api/v1/admin/receipts")
                .param("scopeType", "ORGANIZATION").param("scopeId", SHARED_SLUG)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":1000,\"recipientName\":\"越境\"}"));
    }

    @Test
    void 修繕計画CSV確定_クエリorganization_idに同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(post("/api/v1/TEAM/" + orgBId + "/repair-plan/items/import-csv/confirm")
                .param("organization_id", SHARED_SLUG)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"preview_key\":\"cmp1100\"}"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 種類が変数のパス（/scopes/{scopeType}/{scopeId}）— マスター決定: 数値のみ
    // ═════════════════════════════════════════════════════════════════════

    @Test
    void 募集ペナルティ設定更新_scopes_ORGANIZATION_同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(put("/api/v1/scopes/ORGANIZATION/" + SHARED_SLUG + "/penalty-settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"isEnabled\":true,\"thresholdCount\":3,\"thresholdPeriodDays\":180,"
                        + "\"penaltyDurationDays\":30}"));
    }

    @Test
    void 募集ペナルティ設定取得_scopes_ORGANIZATION_同名slug_400_COMMON_001() throws Exception {
        assertRejectedWithoutWrite(get("/api/v1/scopes/ORGANIZATION/" + SHARED_SLUG + "/penalty-settings"));
    }

    @Test
    void 募集ペナルティ設定取得_数値IDは型変換で400にならない() throws Exception {
        MvcResult result = mockMvc.perform(
                get("/api/v1/scopes/ORGANIZATION/" + orgAId + "/penalty-settings")).andReturn();
        assertThat(result.getResponse().getStatus()).as("数値 ID の正常系は 200（ADMIN 権限のある組織 A）").isEqualTo(200);
    }

    @Test
    void 無断欠席記録_scopes_ORGANIZATION_同名slug_400で書き込まれない() throws Exception {
        assertRejectedWithoutWrite(post("/api/v1/scopes/ORGANIZATION/" + SHARED_SLUG
                + "/recruitment-listings/1/participants/1/no-show"));
    }

    @Test
    void 無断欠席一覧_scopes_TEAM_同名slug_400_COMMON_001() throws Exception {
        // 種類が TEAM でも、パターン上は直前が変数なので slug は解決しない（チーム T にも届かない）
        assertRejectedWithoutWrite(get("/api/v1/scopes/TEAM/" + SHARED_SLUG + "/no-shows"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertRejectedWithoutWrite(MockHttpServletRequestBuilder request) throws Exception {
        Map<String, Long> before = tableCounts();

        MvcResult result = mockMvc.perform(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                .andReturn();

        // 400 の本文は定数で、入力値（slug）や越境先（同名チーム T = 組織 B と同じ ID）の情報を含まない。
        // JSON の数値 ID は引用符で囲まれないため、ID の数字そのものではなく名称・入力値・data の有無で検査する。
        String body = result.getResponse().getContentAsString();
        assertThat(body).as("入力値（slug）をエコーしない").doesNotContain(SHARED_SLUG);
        assertThat(body).as("越境先の組織 B・チーム T の名称を含まない").doesNotContain("CMP1100");
        assertThat(body).as("成功本文（data）を返さない").doesNotContain("\"data\"");
        em.clear();
        assertThat(tableCounts()).as("書込が起きない（型変換で止まる）").isEqualTo(before);
    }

    private Map<String, Long> tableCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : WATCHED_TABLES) {
            counts.put(table, ((Number) em.createNativeQuery("SELECT COUNT(*) FROM " + table)
                    .getSingleResult()).longValue());
        }
        return counts;
    }

    private long nextFreeSharedId() {
        Number maxOrg = (Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM organizations").getSingleResult();
        Number maxTeam = (Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM teams").getSingleResult();
        return Math.max(maxOrg.longValue(), maxTeam.longValue()) + 1000L;
    }

    /** roles は seed と同じ priority で用意する（誤った priority を commit して後続 IT を壊さない。RoleSeedSupport 経由のみ許可）。 */
    private void insertRole(String name, String displayName, int priority, boolean isSystem) {
        RoleSeedSupport.ensureCanonical(em, name);
    }

    private Long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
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
                                + "VALUES (:email, :emailLookup, 'CMP', 'テスト', 'CMP1100 テスト', 'ACTIVE', "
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

    private Long insertOrganization(Long explicitId, String name, String slug) {
        String idColumn = explicitId == null ? "" : "id, ";
        String idValue = explicitId == null ? "" : explicitId + ", ";
        em.createNativeQuery(
                        "INSERT INTO organizations (" + idColumn + "name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (" + idValue + ":name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(Long explicitId, String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:id, :name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("id", explicitId)
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    /** 在籍（left_at NULL）を作る。N1SeedSupport.membership と同じ列構成。 */
    private void insertMembership(Long uid, String scopeType, Long scopeId) {
        em.createNativeQuery(
                        "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
                                + "VALUES (:uid, :st, :sid, 'MEMBER', NOW(), NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("st", scopeType)
                .setParameter("sid", scopeId)
                .executeUpdate();
    }

    private void insertUserRole(Long uid, Long roleIdParam, Long orgIdParam) {
        em.createNativeQuery(
                        "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                                + "VALUES (:uid, :rid, NULL, :oid, NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("rid", roleIdParam)
                .setParameter("oid", orgIdParam)
                .executeUpdate();
    }
}
