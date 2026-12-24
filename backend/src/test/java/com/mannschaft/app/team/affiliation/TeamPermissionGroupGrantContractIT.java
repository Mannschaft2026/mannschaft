package com.mannschaft.app.team.affiliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * F01.2.1 8-D — 権限グループの作成・編集 UI が依存する BE 契約を、実判定（モックしない）で固定する。
 *
 * <ul>
 *   <li>権限カタログ（{@code GET /api/v1/permissions}）の集合 ＝ 権限グループ作成 API が受け付ける {@code permissionIds} の集合
 *       （TEAM/ORGANIZATION 分類を含み、PLATFORM 分類は含まない。組織・チームのどちらで問い合わせても同じ）</li>
 *   <li>{@code /me/permissions} の {@code canGrantAdminOnlyPermissions} ＝ ADMIN 専用権限（MANAGE_ORG_AFFILIATION 等）を含む
 *       権限グループの作成が実際に通るか。FE はこの値で UI を出し分けるので、BE の {@code checkScopeAdminOnly} と一致しなければならない
 *       （SYSTEM_ADMIN とチーム ADMIN の兼任者は、ADMIN 割当があっても拒否される）</li>
 *   <li>権限カタログの認可はスコープの ADMIN+（SYSTEM_ADMIN 単独・DEPUTY 未満は 403 ではなく ADMIN+ の判定どおり）</li>
 * </ul>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F01.2.1 8-D 権限グループ作成 UI の BE 契約（カタログ集合・ADMIN専用権限の付与可否）")
class TeamPermissionGroupGrantContractIT extends TeamAffiliationItSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private TeamFx team;
    private OrgFx org;
    private long ta;
    private long td;
    private long tm;
    private long sysOnly;
    private long sysAndTa;
    private long orgAdmin;
    private String orgPerm;
    private String billingPerm;
    private String platformPerm;
    private String sfx;

    @BeforeEach
    void setUp() {
        seedAffiliationPermission();
        team = newTeam();
        org = newOrg();
        ta = newUser();
        td = newUser();
        tm = newUser();
        sysOnly = newUser();
        sysAndTa = newUser();
        orgAdmin = newUser();
        makeTeamAdmin(ta, team.id());
        makeTeamDeputy(td, team.id());
        makeTeamMember(tm, team.id());
        makeTeamAdmin(sysAndTa, team.id());
        makeOrgAdmin(orgAdmin, org.id());
        MembershipTestHelper.insertUserRole(em, sysOnly, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertUserRole(em, sysAndTa, "SYSTEM_ADMIN", null, null);
        sfx = Long.toString(System.nanoTime());
        orgPerm = "IT8D_ORG_" + sfx;
        platformPerm = "IT8D_PLATFORM_" + sfx;
        insertPermission(orgPerm, "ORGANIZATION");
        billingPerm = "MANAGE_TEAM_BILLING";
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(), NOW() FROM DUAL WHERE NOT EXISTS "
                        + "(SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", billingPerm).executeUpdate();
        insertPermission(platformPerm, "PLATFORM");
        em.flush();
        em.clear();
    }

    private void insertPermission(String name, String scope) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "VALUES (:n, :n, :s, NOW(), NOW())")
                .setParameter("n", name).setParameter("s", scope).executeUpdate();
    }

    private long permissionId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private Set<String> catalogNames(long actor, String scopeType, long scopeId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions")
                        .param("scopeType", scopeType).param("scopeId", String.valueOf(scopeId))
                        .with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        Set<String> names = new TreeSet<>();
        for (JsonNode node : json(result).get("data")) {
            names.add(node.get("name").asText());
        }
        return names;
    }

    private int createGroup(long actor, String name, long permissionId) throws Exception {
        return createGroup(actor, name, "MEMBER", permissionId);
    }

    private int createGroup(long actor, String name, String targetRole, long permissionId) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "name", name, "targetRole", targetRole, "permissionIds", List.of(permissionId)));
        return mockMvc.perform(post("/api/v1/teams/{slug}/permission-groups", team.slug())
                        .with(user(String.valueOf(actor)))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private JsonNode myPermissions(long actor) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/teams/{slug}/me/permissions", team.slug())
                        .with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return json(result).get("data");
    }

    // ---------------------------------------------------------------
    // カタログ集合 ＝ 作成 API が受け付ける集合
    // ---------------------------------------------------------------

    @Test
    @DisplayName("カタログは TEAM/ORGANIZATION 分類を含み PLATFORM 分類を含まず、組織・チームのどちらで問い合わせても同じ集合")
    void カタログの集合はスコープに依らず同じ() throws Exception {
        Set<String> forTeam = catalogNames(ta, "TEAM", team.id());
        Set<String> forOrg = catalogNames(orgAdmin, "ORGANIZATION", org.id());

        assertThat(forTeam).contains(MANAGE_ORG_AFFILIATION, orgPerm).doesNotContain(platformPerm);
        assertThat(forOrg).isEqualTo(forTeam);
    }

    @Test
    @DisplayName("カタログの全項目は作成 API で受け付けられ（201）、カタログに無い PLATFORM 分類は拒否される（グループは作られない）")
    void カタログと作成APIの受け付け集合が一致する() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions")
                        .param("scopeType", "TEAM").param("scopeId", String.valueOf(team.id()))
                        .with(user(String.valueOf(ta)))).andReturn();
        Map<Long, String> roleById = new java.util.LinkedHashMap<>();
        for (JsonNode node : json(result).get("data")) {
            // 付与可能な対象ロールの先頭（課金権限は DEPUTY_ADMIN のみ）で作る
            roleById.put(node.get("id").asLong(), node.get("assignableTargetRoles").get(0).asText());
        }
        assertThat(roleById).isNotEmpty();
        int i = 0;
        for (Map.Entry<Long, String> e : roleById.entrySet()) {
            assertThat(createGroup(ta, "cat-" + sfx + "-" + i++, e.getValue(), e.getKey()))
                    .as("permissionId=%d", e.getKey()).isEqualTo(201);
        }

        String rejected = "plat-" + sfx;
        assertThat(createGroup(ta, rejected, permissionId(platformPerm))).isBetween(400, 499);
        em.flush();
        em.clear();
        assertThat(((Number) em.createNativeQuery("SELECT COUNT(*) FROM permission_groups WHERE name = :n")
                .setParameter("n", rejected).getSingleResult()).longValue()).isZero();
    }

    @Test
    @DisplayName("カタログの認可はスコープの ADMIN+: ADMIN・DEPUTY は 200、MEMBER・SYSTEM_ADMIN 単独・他スコープの ADMIN は 403")
    void カタログの認可はスコープADMIN以上() throws Exception {
        for (long allowed : new long[] {ta, td, sysAndTa}) {
            assertThat(catalogNames(allowed, "TEAM", team.id())).isNotEmpty();
        }
        for (long denied : new long[] {tm, sysOnly, orgAdmin}) {
            int status = mockMvc.perform(get("/api/v1/permissions")
                            .param("scopeType", "TEAM").param("scopeId", String.valueOf(team.id()))
                            .with(user(String.valueOf(denied)))).andReturn().getResponse().getStatus();
            assertThat(status).as("actor=%d", denied).isEqualTo(403);
        }
        int bad = mockMvc.perform(get("/api/v1/permissions")
                        .param("scopeType", "PLATFORM").param("scopeId", String.valueOf(team.id()))
                        .with(user(String.valueOf(ta)))).andReturn().getResponse().getStatus();
        assertThat(bad).isEqualTo(400);
    }

    // ---------------------------------------------------------------
    // カタログの assignableTargetRoles ＝ BE の作成 API が受け付ける対象ロール
    // ---------------------------------------------------------------

    @Test
    @DisplayName("カタログの assignableTargetRoles と、作成 API が受け付ける targetRole が全項目×全ロールで一致する（課金権限は DEPUTY_ADMIN のみ。MEMBER 向けは 400）")
    void カタログの付与可能ロールと作成APIの対象ロール制約が一致する() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions")
                        .param("scopeType", "TEAM").param("scopeId", String.valueOf(team.id()))
                        .with(user(String.valueOf(ta)))).andReturn();
        int n = 0;
        boolean sawBilling = false;
        for (JsonNode item : json(result).get("data")) {
            long id = item.get("id").asLong();
            // 課金権限は BillingPermissionGroupGuard により操作者が ADMIN 本人のときだけ通る（ta は ADMIN）
            List<String> allowed = new ArrayList<>();
            item.get("assignableTargetRoles").forEach(r -> allowed.add(r.asText()));
            if (item.get("name").asText().equals(billingPerm)) {
                sawBilling = true;
                assertThat(allowed).containsExactly("DEPUTY_ADMIN");
            }
            for (String role : List.of("DEPUTY_ADMIN", "MEMBER")) {
                int status = createGroup(ta, "role-" + sfx + "-" + n++, role, id);
                if (allowed.contains(role)) {
                    assertThat(status).as("許可された組合せ perm=%s role=%s", item.get("name"), role).isEqualTo(201);
                } else {
                    assertThat(status).as("拒否される組合せ perm=%s role=%s", item.get("name"), role).isEqualTo(400);
                }
            }
        }
        assertThat(sawBilling).as("課金権限がカタログにある").isTrue();
    }

    // ---------------------------------------------------------------
    // FE が使う canGrantAdminOnlyPermissions ＝ BE の実判定
    // ---------------------------------------------------------------

    // ---------------------------------------------------------------
    // MANAGE_CONTENT は ADMIN だけが付けられる（CMP-261224-1219）
    // ---------------------------------------------------------------

    @Test
    @DisplayName("MANAGE_CONTENT: DEPUTY_ADMIN は作成・権限追加・更新・複製・削除・自分や他人への割当が 403、ADMIN は可（チーム）")
    void MANAGE_CONTENTはチームADMINだけが扱える() throws Exception {
        long otherDeputy = newUser();
        makeTeamDeputy(otherDeputy, team.id());
        assertManageContentIsAdminOnly("teams", team.slug(), ta, td, otherDeputy);
    }

    @Test
    @DisplayName("MANAGE_CONTENT: DEPUTY_ADMIN は作成・権限追加・更新・複製・削除・自分や他人への割当が 403、ADMIN は可（組織）")
    void MANAGE_CONTENTは組織ADMINだけが扱える() throws Exception {
        long deputy = newUser();
        long otherDeputy = newUser();
        makeOrgDeputy(deputy, org.id());
        makeOrgDeputy(otherDeputy, org.id());
        assertManageContentIsAdminOnly("organizations", org.slug(), orgAdmin, deputy, otherDeputy);
    }

    private void assertManageContentIsAdminOnly(String scopePath, String slug, long admin, long deputy,
                                                long otherDeputy) throws Exception {
        String base = "/api/v1/" + scopePath + "/" + slug;
        ensurePermission("MANAGE_CONTENT");
        long content = permissionId("MANAGE_CONTENT");
        long ordinary = permissionId(orgPerm);

        assertThat(status(post(base + "/permission-groups"), deputy, groupBody("cm-deputy-" + sfx, content)))
                .as("作成").isEqualTo(403);
        long contentGroup = createdId(base, admin, "cm-" + sfx, content);
        long ordinaryGroup = createdId(base, deputy, "cm-plain-" + sfx, ordinary);

        assertThat(status(patch(base + "/permission-groups/" + ordinaryGroup), deputy,
                groupBody("cm-plain-" + sfx, ordinary, content))).as("権限追加").isEqualTo(403);
        assertThat(status(patch(base + "/permission-groups/" + contentGroup), deputy,
                groupBody("cm-" + sfx, ordinary))).as("権限を外す更新").isEqualTo(403);
        assertThat(status(post("/api/v1/admin/permission-groups/" + contentGroup + "/duplicate"), deputy, null))
                .as("複製").isEqualTo(403);
        assertThat(status(delete("/api/v1/admin/permission-groups/" + contentGroup), deputy, null))
                .as("削除").isEqualTo(403);

        String assign = objectMapper.writeValueAsString(Map.of("groupIds", List.of(contentGroup)));
        String clear = objectMapper.writeValueAsString(Map.of("groupIds", List.of()));
        for (long target : new long[] {deputy, otherDeputy}) {
            String url = base + "/members/" + target + "/permission-groups";
            assertThat(status(put(url), deputy, assign)).as("割当 target=%d", target).isEqualTo(403);
            assertThat(assignmentCount(target, contentGroup)).isZero();
            assertThat(status(put(url), admin, assign)).as("ADMIN の割当").isEqualTo(200);
            assertThat(assignmentCount(target, contentGroup)).isEqualTo(1L);
            assertThat(status(put(url), deputy, clear)).as("剥奪 target=%d", target).isEqualTo(403);
            assertThat(assignmentCount(target, contentGroup)).isEqualTo(1L);
        }
        // 単件の割当・解除（管理 API）も同じ扱い。
        String scopeType = scopePath.equals("teams") ? "TEAM" : "ORGANIZATION";
        long scopeId = scopePath.equals("teams") ? team.id() : org.id();
        String query = "?scopeType=" + scopeType + "&scopeId=" + scopeId;
        String single = "/api/v1/admin/permission-groups/" + contentGroup;
        assertThat(status(patch(single + "/unassign/" + deputy + query), deputy, null)).as("単件解除").isEqualTo(403);
        assertThat(status(patch(single + "/unassign/" + deputy + query), admin, null)).isEqualTo(200);
        assertThat(status(patch(single + "/assign/" + deputy + query), deputy, null)).as("単件割当").isEqualTo(403);
        assertThat(assignmentCount(deputy, contentGroup)).isZero();
        assertThat(status(patch(single + "/assign/" + deputy + query), admin, null)).isEqualTo(200);
        assertThat(assignmentCount(deputy, contentGroup)).isEqualTo(1L);

        assertThat(status(patch(base + "/permission-groups/" + contentGroup), admin,
                groupBody("cm-" + sfx, content, ordinary))).as("ADMIN の更新").isEqualTo(200);
    }

    private void makeOrgDeputy(long userId, long orgId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, "DEPUTY_ADMIN", null, orgId);
    }

    private void ensurePermission(String name) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(), NOW() FROM DUAL WHERE NOT EXISTS "
                        + "(SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", name).executeUpdate();
    }

    private String groupBody(String name, Long... permissionIds) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "name", name, "targetRole", "DEPUTY_ADMIN", "permissionIds", List.of(permissionIds)));
    }

    private int status(MockHttpServletRequestBuilder request, long actor, String body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(request.with(user(String.valueOf(actor)))).andReturn().getResponse().getStatus();
    }

    private long createdId(String base, long actor, String name, long permissionId) throws Exception {
        MvcResult result = mockMvc.perform(post(base + "/permission-groups")
                        .with(user(String.valueOf(actor)))
                        .contentType(MediaType.APPLICATION_JSON).content(groupBody(name, permissionId)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return json(result).get("data").get("id").asLong();
    }

    private long assignmentCount(long userId, long groupId) {
        em.flush();
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM user_permission_groups WHERE user_id = :u AND group_id = :g")
                .setParameter("u", userId).setParameter("g", groupId).getSingleResult()).longValue();
    }

    @Test
    @DisplayName("canGrantAdminOnlyPermissions は、ADMIN 専用権限を含むグループを作れるか（BE の checkScopeAdminOnly）と一致する")
    void canGrantAdminOnlyPermissionsはBEの判定と一致する() throws Exception {
        long affiliation = permissionId(MANAGE_ORG_AFFILIATION);
        long ordinary = permissionId(orgPerm);
        int n = 0;
        // actor, 期待 scopeAdmin, 期待 canGrant
        Object[][] cases = {
                {ta, true, true},        // チーム ADMIN
                {sysAndTa, true, false}, // SYSTEM_ADMIN 兼任: ADMIN 割当はあるが ADMIN 専用権限は付与・剥奪できない
                {td, false, false},      // DEPUTY_ADMIN
        };
        for (Object[] c : cases) {
            long actor = (long) c[0];
            JsonNode me = myPermissions(actor);
            assertThat(me.get("scopeAdmin").asBoolean()).as("scopeAdmin actor=%d", actor).isEqualTo((boolean) c[1]);
            boolean canGrant = me.get("canGrantAdminOnlyPermissions").asBoolean();
            assertThat(canGrant).as("canGrant actor=%d", actor).isEqualTo((boolean) c[2]);

            int adminOnlyStatus = createGroup(actor, "grant-" + sfx + "-" + n++, affiliation);
            assertThat(adminOnlyStatus >= 200 && adminOnlyStatus < 300)
                    .as("ADMIN 専用権限を含む作成が通るか actor=%d status=%d", actor, adminOnlyStatus).isEqualTo(canGrant);
            if (!canGrant) {
                assertThat(adminOnlyStatus).isEqualTo(403);
            }
        }
        // 兼任者でも ADMIN 専用でない権限のグループは作れる（UI 全体を閉じない）
        assertThat(createGroup(sysAndTa, "ordinary-" + sfx, ordinary)).isEqualTo(201);
    }
}
