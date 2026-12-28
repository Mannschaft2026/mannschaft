package com.mannschaft.app.notification.confirmable.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261020-1531 PR-A2（AC-1531-03 の確認通知）— クイック確認（確認通知）の BE 操作ごとの許可・拒否を、
 * ロール横断で契約 IT に固定する（陣立て書 §4.2。本行は認可を変えず、現行の契約を固定するだけ）。
 *
 * <p>既存 IT が覆う組合せは参照だけにし（{@code ConfirmableNotificationScopeContractIT}: チーム・組織の ADMIN／MEMBER／非所属／
 * 他スコープ ADMIN の送信・一覧・設定・プレビュー、{@code ConfirmableRecipientGroupAndSendAuthzIT}: 組織の送信・宛先グループ作成の
 * DEPUTY（既定付与あり・なし）と MEMBER、既存 ID の操作は {@code ConfirmableNotificationExistenceOracleContractIT}）、
 * ここでは穴を埋める: 委任なしの DEPUTY（V216 の既定付与）・委任ありの DEPUTY・SEND_NOTIFICATION 付きの MEMBER・SUPPORTER・GUEST・
 * SYSTEM_ADMIN 単独・未認証、チームの公開と MEMBERS_AND_ABOVE、宛先グループの更新・削除、チームの宛先グループ。</p>
 *
 * <ul>
 *   <li>送信・宛先プレビュー・設定の更新・宛先グループの作成／更新／削除（{@code checkAdminOrHasPermissionInScope(…, SEND_NOTIFICATION)}）:
 *       A・D−・D+ は許可（403 にならない）。M・M+N・S・G・X・他A・SA は 403 COMMON_002。未認証は 2xx にならない。</li>
 *   <li>一覧・設定の取得・宛先グループの一覧（{@code checkScopeContentAccess}）: 在籍の M・M+N・D・A は 200。公開チームの S は 200、
 *       MEMBERS_AND_ABOVE の S/G は 403。X・他A は 403。SA・未認証は 2xx にならない（既存の status は変えない）。
 *       組織は在籍（memberships）で判定し、在籍の S は 200、G（GUEST の user_roles だけで在籍なし）は 403。</li>
 * </ul>
 *
 * <p>公開チームの G（memberships 無し）の閲覧は §4.2 の記述と実装が食い違う既知の点（CMP-261227-0044 で裁可）で、ここでは固定しない。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1531 PR-A2 クイック確認（確認通知）の操作ごとの許可・拒否（ロール横断）")
class ConfirmableManageRoleMatrixContractIT extends AbstractMySqlIntegrationTest {

    private static final String SEND_NOTIFICATION = "SEND_NOTIFICATION";
    private static final String V216 = "db/migration/V216.20260918083734__add_send_notification_permission.sql";
    /** 他の IT のユーザー ID と重ならない帯。 */
    private static final AtomicLong USER_SEQ = new AtomicLong(941_531_000L);
    private static final AtomicLong SLUG_SEQ = new AtomicLong();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @PersistenceContext
    private EntityManager em;

    /** 一つのスコープの登場人物。 */
    private record Cast(String base, long scopeId, String targetType, Map<String, Long> actors) {
    }

    @BeforeEach
    void seed() {
        for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        for (String sql : migrationStatements()) {
            em.createNativeQuery(sql).executeUpdate();
        }
        em.flush();
    }

    // =====================================================================
    // 管理操作（SEND_NOTIFICATION の門）
    // =====================================================================

    @Test
    @DisplayName("チーム（公開・MEMBERS_AND_ABOVE）: 送信・プレビュー・設定更新・宛先グループ作成／更新／削除は A・D−・D+ だけ。ほかは 403 COMMON_002")
    void チームの管理操作() throws Exception {
        for (String visibility : List.of("PUBLIC", "MEMBERS_AND_ABOVE")) {
            Cast cast = teamCast(visibility);
            verifyManageOperations(cast, "チーム(" + visibility + ")");
        }
    }

    @Test
    @DisplayName("組織: 送信・プレビュー・設定更新・宛先グループ作成／更新／削除は A・D−・D+ だけ。ほかは 403 COMMON_002")
    void 組織の管理操作() throws Exception {
        verifyManageOperations(orgCast(), "組織");
    }

    @Test
    @DisplayName("V216 の既定付与を外した状態では、委任された D+ だけが通り、委任なしの D− は 403（判定は SEND_NOTIFICATION）")
    void 既定付与なしでは委任だけが効く() throws Exception {
        removeDeputyDefaultGrant();
        for (Cast cast : List.of(teamCast("PUBLIC"), orgCast())) {
            long deputy = cast.actors().get("D-");
            long delegated = cast.actors().get("D+");
            for (String op : List.of("send", "preview", "settings", "groupCreate")) {
                assertDenied(cast, op, deputy, cast.base() + " D−（既定付与なし） " + op);
                assertAllowed(cast, op, delegated, cast.base() + " D+（委任あり） " + op);
            }
        }
    }

    private void verifyManageOperations(Cast cast, String label) throws Exception {
        UUID adminGroup = createGroup(cast, cast.actors().get("A"));
        for (String role : List.of("A", "D-", "D+")) {
            long actor = cast.actors().get(role);
            for (String op : List.of("send", "preview", "settings", "groupCreate")) {
                assertAllowed(cast, op, actor, label + " " + role + " " + op);
            }
            // 更新・削除は自分で作ったグループで確かめる（認可を通った後の 404 で許可を誤認しない）
            UUID own = createGroup(cast, actor);
            assertStatus(request(cast, "groupUpdate", own), actor, 200, label + " " + role + " groupUpdate");
            assertStatus(request(cast, "groupDelete", own), actor, 204, label + " " + role + " groupDelete");
        }
        for (String role : List.of("M", "M+N", "S", "G", "X", "OTHER_A", "SA")) {
            Long actor = cast.actors().get(role);
            if (actor == null) {
                continue;
            }
            for (String op : List.of("send", "preview", "settings", "groupCreate", "groupUpdate", "groupDelete")) {
                assertDenied(cast, op, actor, adminGroup, label + " " + role + " " + op);
            }
        }
        for (String op : List.of("send", "preview", "settings", "groupCreate", "groupUpdate", "groupDelete")) {
            MvcResult result = mockMvc.perform(request(cast, op, adminGroup)).andReturn();
            assertThat(result.getResponse().getStatus() / 100).as("%s 未認証 %s は 2xx にならない", label, op).isNotEqualTo(2);
        }
    }

    // =====================================================================
    // 閲覧（checkScopeContentAccess）
    // =====================================================================

    @Test
    @DisplayName("チーム: 一覧・設定取得・宛先グループ一覧は在籍の M・M+N・D・A が 200、公開チームの S は 200、MEMBERS_AND_ABOVE の S/G・X・他A は 403、SA・未認証は 2xx にならない")
    void チームの閲覧() throws Exception {
        for (String visibility : List.of("PUBLIC", "MEMBERS_AND_ABOVE")) {
            Cast cast = teamCast(visibility);
            String label = "チーム(" + visibility + ")";
            List<String> allowed = new ArrayList<>(List.of("M", "M+N", "D-", "D+", "A"));
            List<String> denied = new ArrayList<>(List.of("X", "OTHER_A"));
            if ("PUBLIC".equals(visibility)) {
                allowed.add("S");
            } else {
                denied.addAll(List.of("S", "G"));
            }
            verifyReadOperations(cast, label, allowed, denied);
        }
    }

    @Test
    @DisplayName("組織: 一覧・設定取得・宛先グループ一覧は在籍の M・M+N・S・D・A が 200、G（在籍なし）・X・他A は 403、SA・未認証は 2xx にならない")
    void 組織の閲覧() throws Exception {
        // G は GUEST の user_roles だけで memberships（在籍）が無い（RoleKind に GUEST は無く、GUEST は在籍を持てない）。
        // 組織の閲覧系は在籍（checkMembership = memberships）で判定するため 403（Codex 検分 中-4。現行実装の実測で確定）。
        verifyReadOperations(orgCast(), "組織", List.of("M", "M+N", "S", "D-", "D+", "A"), List.of("G", "X", "OTHER_A"));
    }

    private void verifyReadOperations(Cast cast, String label, List<String> allowed, List<String> denied) throws Exception {
        for (String op : List.of("list", "settingsGet", "groupList")) {
            for (String role : allowed) {
                assertStatus(request(cast, op, null), cast.actors().get(role), 200, label + " " + role + " " + op);
            }
            for (String role : denied) {
                assertStatus(request(cast, op, null), cast.actors().get(role), 403, label + " " + role + " " + op);
            }
            MvcResult sa = mockMvc.perform(request(cast, op, null).with(user(String.valueOf(cast.actors().get("SA"))))).andReturn();
            assertThat(sa.getResponse().getStatus() / 100).as("%s SA %s は 2xx にならない", label, op).isNotEqualTo(2);
            MvcResult anonymous = mockMvc.perform(request(cast, op, null)).andReturn();
            assertThat(anonymous.getResponse().getStatus() / 100).as("%s 未認証 %s は 2xx にならない", label, op).isNotEqualTo(2);
        }
    }

    // =====================================================================
    // 要求と判定
    // =====================================================================

    private MockHttpServletRequestBuilder request(Cast cast, String op, UUID groupId) throws Exception {
        String root = "/api/v1/" + cast.base() + "/" + cast.scopeId();
        return switch (op) {
            case "send" -> post(root + "/confirmable-notifications").contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "CMP-261020-1531 送信", "recipientUserIds", List.of(cast.actors().get("M")))));
            case "preview" -> post(root + "/confirmable-notifications/recipient-preview")
                    .contentType(MediaType.APPLICATION_JSON).content("{}");
            case "settings" -> put(root + "/confirmable-notification-settings").contentType(MediaType.APPLICATION_JSON).content("{}");
            case "groupCreate" -> post(root + "/confirmable-recipient-groups").contentType(MediaType.APPLICATION_JSON)
                    .content(json(groupBody(cast)));
            case "groupUpdate" -> put(root + "/confirmable-recipient-groups/" + groupId).contentType(MediaType.APPLICATION_JSON)
                    .content(json(groupBody(cast)));
            case "groupDelete" -> delete(root + "/confirmable-recipient-groups/" + groupId);
            case "list" -> get(root + "/confirmable-notifications");
            case "settingsGet" -> get(root + "/confirmable-notification-settings");
            case "groupList" -> get(root + "/confirmable-recipient-groups");
            default -> throw new IllegalArgumentException(op);
        };
    }

    private void assertAllowed(Cast cast, String op, long actor, String label) throws Exception {
        MvcResult result = mockMvc.perform(request(cast, op, null).with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s: 許可（2xx）。応答=%s", label, result.getResponse().getContentAsString())
                .isBetween(200, 299);
    }

    private void assertDenied(Cast cast, String op, long actor, String label) throws Exception {
        assertDenied(cast, op, actor, UUID.randomUUID(), label);
    }

    private void assertDenied(Cast cast, String op, long actor, UUID groupId, String label) throws Exception {
        MvcResult result = mockMvc.perform(request(cast, op, groupId).with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s: 403。応答=%s", label, result.getResponse().getContentAsString())
                .isEqualTo(403);
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("error").path("code").asText()).as("%s: COMMON_002", label).isEqualTo("COMMON_002");
    }

    private void assertStatus(MockHttpServletRequestBuilder builder, long actor, int expected, String label) throws Exception {
        MvcResult result = mockMvc.perform(builder.with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s。応答=%s", label, result.getResponse().getContentAsString())
                .isEqualTo(expected);
    }

    private UUID createGroup(Cast cast, long actor) throws Exception {
        MvcResult result = mockMvc.perform(request(cast, "groupCreate", null).with(user(String.valueOf(actor)))).andReturn();
        assertThat(result.getResponse().getStatus()).as("宛先グループの作成（actor=%d）。応答=%s", actor,
                result.getResponse().getContentAsString()).isEqualTo(201);
        return UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText());
    }

    private Map<String, Object> groupBody(Cast cast) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("type", cast.targetType());
        target.put("id", cast.scopeId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "CMP-261020-1531 宛先-" + SLUG_SEQ.incrementAndGet());
        body.put("targets", List.of(target));
        return body;
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    // =====================================================================
    // 登場人物
    // =====================================================================

    private Cast teamCast(String visibility) {
        long teamId = insertTeam(visibility);
        long otherTeamId = insertTeam("PUBLIC");
        Map<String, Long> actors = new LinkedHashMap<>();
        actors.put("A", teamAdmin(teamId, "ADMIN"));
        actors.put("D-", teamAdmin(teamId, "DEPUTY_ADMIN"));
        long delegated = teamAdmin(teamId, "DEPUTY_ADMIN");
        MembershipTestHelper.assignPermissionGroup(em, delegated, teamId, null, "DEPUTY_ADMIN", SEND_NOTIFICATION);
        actors.put("D+", delegated);
        actors.put("M", membership(ScopeType.TEAM, teamId, RoleKind.MEMBER));
        long memberWithNotification = membership(ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, memberWithNotification, teamId, null, "MEMBER", SEND_NOTIFICATION);
        actors.put("M+N", memberWithNotification);
        actors.put("S", membership(ScopeType.TEAM, teamId, RoleKind.SUPPORTER));
        long guest = newUser();
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamId, null);
        actors.put("G", guest);
        actors.put("X", newUser());
        actors.put("OTHER_A", teamAdmin(otherTeamId, "ADMIN"));
        long systemAdmin = newUser();
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        actors.put("SA", systemAdmin);
        em.flush();
        em.clear();
        return new Cast("teams", teamId, "TEAM", actors);
    }

    private Cast orgCast() {
        long orgId = insertOrganization();
        long otherOrgId = insertOrganization();
        Map<String, Long> actors = new LinkedHashMap<>();
        actors.put("A", orgAdmin(orgId, "ADMIN"));
        actors.put("D-", orgAdmin(orgId, "DEPUTY_ADMIN"));
        long delegated = orgAdmin(orgId, "DEPUTY_ADMIN");
        MembershipTestHelper.assignPermissionGroup(em, delegated, null, orgId, "DEPUTY_ADMIN", SEND_NOTIFICATION);
        actors.put("D+", delegated);
        actors.put("M", membership(ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER));
        long memberWithNotification = membership(ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, memberWithNotification, null, orgId, "MEMBER", SEND_NOTIFICATION);
        actors.put("M+N", memberWithNotification);
        actors.put("S", membership(ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER));
        // G: GUEST の user_roles だけ。memberships（在籍）は無い（GUEST は在籍を持てない）
        long guest = newUser();
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", null, orgId);
        actors.put("G", guest);
        actors.put("X", newUser());
        actors.put("OTHER_A", orgAdmin(otherOrgId, "ADMIN"));
        long systemAdmin = newUser();
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        actors.put("SA", systemAdmin);
        em.flush();
        em.clear();
        return new Cast("organizations", orgId, "ORGANIZATION", actors);
    }

    private long newUser() {
        long id = USER_SEQ.incrementAndGet();
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private long membership(ScopeType scopeType, long scopeId, RoleKind kind) {
        long id = newUser();
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, kind);
        return id;
    }

    private long teamAdmin(long teamId, String role) {
        long id = membership(ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, role, teamId, null);
        return id;
    }

    private long orgAdmin(long orgId, String role) {
        long id = membership(ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, role, null, orgId);
        return id;
    }

    private long insertTeam(String visibility) {
        String slug = "cmr-t-" + SLUG_SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "lifecycle_status, created_at, updated_at) "
                        + "VALUES (:name, :visibility, 1, 0, 0, :slug, 'ACTIVE', NOW(), NOW())")
                .setParameter("name", "確認通知契約チーム" + slug)
                .setParameter("visibility", visibility)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private long insertOrganization() {
        String slug = "cmr-o-" + SLUG_SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, lifecycle_status, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, 'ACTIVE', NOW(), NOW())")
                .setParameter("name", "確認通知契約組織" + slug)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private void removeDeputyDefaultGrant() {
        em.createNativeQuery("DELETE rp FROM role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id "
                        + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :perm")
                .setParameter("perm", SEND_NOTIFICATION).executeUpdate();
        em.flush();
    }

    private List<String> migrationStatements() {
        String raw;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(V216)) {
            assertThat(in).as("migration が classpath 上にある: " + V216).isNotNull();
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("migration の読み出しに失敗した: " + V216, e);
        }
        StringBuilder stripped = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            stripped.append(line).append('\n');
        }
        List<String> statements = new ArrayList<>();
        for (String part : stripped.toString().split(";")) {
            String sql = part.trim();
            if (!sql.isEmpty()) {
                statements.add(sql);
            }
        }
        return statements;
    }
}
