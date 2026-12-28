package com.mannschaft.app.team.affiliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261020-1531 PR-A2（AC-1531-05・AC-1531-03 の確認通知）— {@code GET /{teams|organizations}/{slug}/me/permissions} の
 * {@code canManageConfirmable} が、確認通知の送信・宛先プレビュー・設定・宛先グループの門
 * （{@code checkAdminOrHasPermissionInScope(…, "SEND_NOTIFICATION")}）と同じ値
 * （{@link AccessControlService#hasAdminOrPermissionInScope}）になることを実判定で固定する。
 *
 * <p>FE はクイック確認の資格（サイドバー・middleware・回覧板の案内）をこの値で決める。DEPUTY_ADMIN は V216 の既定付与で
 * SEND_NOTIFICATION を持つので、委任なしでも true。MEMBER は権限グループで SEND_NOTIFICATION を持っていても送信が 403 なので false。
 * 非所属・SYSTEM_ADMIN 単独は 2xx にならないか false（既存の契約は変えない）。</p>
 *
 * <p>応答の真偽値はコンストラクタの位置引数で組み立てるため、取り違え（例: canCreateVoteSession と入れ替え）を
 * 検出できるよう、結果が分かれる入力で同じ応答をキー名ごとに照合する（§3.4）。閲覧上限の超過（非公開チームで在籍を失ってロールだけ
 * 残った ADMIN）では、ほかの判定値と同じく false を返す。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1531 PR-A2 me/permissions の canManageConfirmable（確認通知の門と一致）")
class MyPermissionsCanManageConfirmableIT extends TeamAffiliationItSupport {

    private static final String SEND_NOTIFICATION = "SEND_NOTIFICATION";
    private static final String MANAGE_VOTES = "MANAGE_VOTES";
    private static final String V216 = "db/migration/V216.20260918083734__add_send_notification_permission.sql";
    /** 照合するキー（§3.4）。 */
    private static final List<String> KEYS =
            List.of("canManageReservations", "canCreateVoteSession", "scopeAdminOrDeputy", "canManageConfirmable");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AccessControlService accessControlService;

    private TeamFx team;
    private OrgFx org;

    @BeforeEach
    void setUp() {
        for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        // 本番の SEND_NOTIFICATION（カタログ・ADMIN と DEPUTY_ADMIN の既定付与）は V216 の本文をそのまま流して作る
        for (String sql : migrationStatements()) {
            em.createNativeQuery(sql).executeUpdate();
        }
        team = newTeam();
        org = newOrg();
        em.flush();
    }

    // =====================================================================
    // 呼び出し
    // =====================================================================

    private MvcResult call(String base, String slug, long actor) throws Exception {
        return mockMvc.perform(get("/api/v1/" + base + "/{slug}/me/permissions", slug)
                .with(user(String.valueOf(actor)))).andReturn();
    }

    private JsonNode me(String base, String slug, long actor) throws Exception {
        MvcResult result = call(base, slug, actor);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private void assertConfirmable(String base, String slug, long actor, boolean expected, String label) throws Exception {
        JsonNode flag = me(base, slug, actor).path("canManageConfirmable");
        assertThat(flag.isBoolean()).as("%s: canManageConfirmable が応答に含まれる（真偽値）", label).isTrue();
        assertThat(flag.asBoolean()).as(label).isEqualTo(expected);
    }

    /** 非所属・SYSTEM_ADMIN 単独: 2xx にならないか、200 なら canManageConfirmable が false（既存の status は変えない）。 */
    private void assertNotManageableOrDenied(String base, String slug, long actor, String label) throws Exception {
        MvcResult result = call(base, slug, actor);
        int status = result.getResponse().getStatus();
        if (status / 100 != 2) {
            return;
        }
        JsonNode flag = objectMapper.readTree(result.getResponse().getContentAsString()).get("data").path("canManageConfirmable");
        assertThat(flag.isBoolean()).as("%s: 200 なら canManageConfirmable が応答に含まれる", label).isTrue();
        assertThat(flag.asBoolean()).as("%s: 200 なら canManageConfirmable=false", label).isFalse();
    }

    private void assertKeys(String base, String slug, long actor, Map<String, Boolean> expected, String label) throws Exception {
        JsonNode data = me(base, slug, actor);
        Map<String, Object> actual = new LinkedHashMap<>();
        for (String key : KEYS) {
            JsonNode node = data.path(key);
            actual.put(key, node.isBoolean() ? node.asBoolean() : "（無い・真偽値でない: " + node + "）");
        }
        assertThat(actual).as("%s: 判定値をキー名ごとに照合", label).isEqualTo(new LinkedHashMap<String, Object>(expected));
    }

    private static Map<String, Boolean> keys(boolean reservations, boolean vote, boolean adminOrDeputy, boolean confirmable) {
        Map<String, Boolean> map = new LinkedHashMap<>();
        map.put("canManageReservations", reservations);
        map.put("canCreateVoteSession", vote);
        map.put("scopeAdminOrDeputy", adminOrDeputy);
        map.put("canManageConfirmable", confirmable);
        return map;
    }

    // =====================================================================
    // 区分
    // =====================================================================

    @Test
    @DisplayName("チーム: D−（V216 の既定付与）・D+・A は true、M・M+N（送信は 403）は false、非所属・SA 単独は 2xx でないか false、門と一致")
    void チームの区分() throws Exception {
        long admin = newUser();
        long deputy = newUser();
        long deputyDelegated = newUser();
        long member = newUser();
        long memberWithNotification = newUser();
        long outsider = newUser();
        long systemAdmin = newUser();
        makeTeamAdmin(admin, team.id());
        makeTeamDeputy(deputy, team.id());
        makeTeamDeputy(deputyDelegated, team.id());
        MembershipTestHelper.assignPermissionGroup(em, deputyDelegated, team.id(), null, "DEPUTY_ADMIN", SEND_NOTIFICATION);
        makeTeamMember(member, team.id());
        makeTeamMember(memberWithNotification, team.id());
        MembershipTestHelper.assignPermissionGroup(em, memberWithNotification, team.id(), null, "MEMBER", SEND_NOTIFICATION);
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();

        assertConfirmable("teams", team.slug(), deputy, true, "委任なしの DEPUTY_ADMIN（V216 の既定付与）");
        assertConfirmable("teams", team.slug(), deputyDelegated, true, "SEND_NOTIFICATION を委任された DEPUTY_ADMIN");
        assertConfirmable("teams", team.slug(), admin, true, "ADMIN");
        assertConfirmable("teams", team.slug(), member, false, "MEMBER");
        assertConfirmable("teams", team.slug(), memberWithNotification, false, "SEND_NOTIFICATION 付きの MEMBER（送信は 403）");
        assertNotManageableOrDenied("teams", team.slug(), outsider, "非所属");
        assertNotManageableOrDenied("teams", team.slug(), systemAdmin, "SYSTEM_ADMIN 単独");

        for (long actor : new long[] {admin, deputy, deputyDelegated, member, memberWithNotification, outsider, systemAdmin}) {
            MvcResult result = call("teams", team.slug(), actor);
            if (result.getResponse().getStatus() != 200) {
                continue;
            }
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString()).get("data")
                    .path("canManageConfirmable").asBoolean())
                    .as("actor=%d: 確認通知の門（hasAdminOrPermissionInScope SEND_NOTIFICATION）と一致", actor)
                    .isEqualTo(accessControlService.hasAdminOrPermissionInScope(actor, team.id(), "TEAM", SEND_NOTIFICATION));
        }
    }

    @Test
    @DisplayName("組織: D−・D+・A は true、M・M+N は false、非所属・SA 単独は 2xx でないか false、門と一致")
    void 組織の区分() throws Exception {
        long admin = newUser();
        long deputy = newUser();
        long deputyDelegated = newUser();
        long member = newUser();
        long memberWithNotification = newUser();
        long outsider = newUser();
        long systemAdmin = newUser();
        makeOrgAdmin(admin, org.id());
        makeOrgDeputy(deputy);
        makeOrgDeputy(deputyDelegated);
        MembershipTestHelper.assignPermissionGroup(em, deputyDelegated, null, org.id(), "DEPUTY_ADMIN", SEND_NOTIFICATION);
        MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, org.id(), RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberWithNotification, ScopeType.ORGANIZATION, org.id(), RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, memberWithNotification, null, org.id(), "MEMBER", SEND_NOTIFICATION);
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();

        assertConfirmable("organizations", org.slug(), deputy, true, "組織 委任なしの DEPUTY_ADMIN（V216 の既定付与）");
        assertConfirmable("organizations", org.slug(), deputyDelegated, true, "組織 SEND_NOTIFICATION を委任された DEPUTY_ADMIN");
        assertConfirmable("organizations", org.slug(), admin, true, "組織 ADMIN");
        assertConfirmable("organizations", org.slug(), member, false, "組織 MEMBER");
        assertConfirmable("organizations", org.slug(), memberWithNotification, false, "組織 SEND_NOTIFICATION 付きの MEMBER");
        assertNotManageableOrDenied("organizations", org.slug(), outsider, "組織 非所属");
        assertNotManageableOrDenied("organizations", org.slug(), systemAdmin, "組織 SYSTEM_ADMIN 単独");

        for (long actor : new long[] {admin, deputy, deputyDelegated, member, memberWithNotification, outsider, systemAdmin}) {
            MvcResult result = call("organizations", org.slug(), actor);
            if (result.getResponse().getStatus() != 200) {
                continue;
            }
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString()).get("data")
                    .path("canManageConfirmable").asBoolean())
                    .as("actor=%d: 確認通知の門と一致", actor)
                    .isEqualTo(accessControlService.hasAdminOrPermissionInScope(actor, org.id(), "ORGANIZATION", SEND_NOTIFICATION));
        }
    }

    // =====================================================================
    // キー名ごとの照合（§3.4）
    // =====================================================================

    @Test
    @DisplayName("キー照合: SEND_NOTIFICATION だけを持つ D（チーム・組織）は canManageConfirmable だけ true 側に分かれる")
    void 結果が分かれる入力_確認通知だけ() throws Exception {
        long deputy = newUser();
        long orgDeputy = newUser();
        long admin = newUser();
        long member = newUser();
        makeTeamDeputy(deputy, team.id());
        makeOrgDeputy(orgDeputy);
        makeTeamAdmin(admin, team.id());
        makeTeamMember(member, team.id());
        em.flush();
        em.clear();

        // 予約（MANAGE_RESERVATIONS）・投票（MANAGE_VOTES）は無く、DEPUTY なので scopeAdminOrDeputy は true
        assertKeys("teams", team.slug(), deputy, keys(false, false, true, true), "チーム D（SEND_NOTIFICATION は既定付与だけ）");
        // 組織は予約が常に false
        assertKeys("organizations", org.slug(), orgDeputy, keys(false, false, true, true), "組織 D（SEND_NOTIFICATION は既定付与だけ）");
        assertKeys("teams", team.slug(), admin, keys(true, true, true, true), "チーム ADMIN");
        assertKeys("teams", team.slug(), member, keys(false, false, false, false), "チーム MEMBER");
    }

    @Test
    @DisplayName("キー照合: DEPUTY の既定付与を外した状態で MANAGE_VOTES だけを持つ D は canManageConfirmable だけ false 側に分かれる")
    void 結果が分かれる入力_投票だけ() throws Exception {
        removeDeputyDefaultGrant();
        long deputyVotesOnly = newUser();
        long deputyNotificationOnly = newUser();
        makeTeamDeputy(deputyVotesOnly, team.id());
        MembershipTestHelper.assignPermissionGroup(em, deputyVotesOnly, team.id(), null, "DEPUTY_ADMIN", MANAGE_VOTES);
        makeTeamDeputy(deputyNotificationOnly, team.id());
        MembershipTestHelper.assignPermissionGroup(em, deputyNotificationOnly, team.id(), null, "DEPUTY_ADMIN", SEND_NOTIFICATION);
        em.flush();
        em.clear();

        assertKeys("teams", team.slug(), deputyVotesOnly, keys(false, true, true, false),
                "MANAGE_VOTES だけの D（既定付与なし）");
        assertKeys("teams", team.slug(), deputyNotificationOnly, keys(false, false, true, true),
                "SEND_NOTIFICATION を委任された D（既定付与なし）");
    }

    @Test
    @DisplayName("キー照合（組織。Codex 検分 中-3）: DEPUTY の既定付与を外すと、委任なしの組織 D は scopeAdminOrDeputy=true・canManageConfirmable=false に分かれる")
    void 結果が分かれる入力_組織_既定付与なし() throws Exception {
        removeDeputyDefaultGrant();
        long orgDeputyPlain = newUser();
        long orgDeputyVotesOnly = newUser();
        long orgDeputyNotificationOnly = newUser();
        makeOrgDeputy(orgDeputyPlain);
        makeOrgDeputy(orgDeputyVotesOnly);
        MembershipTestHelper.assignPermissionGroup(em, orgDeputyVotesOnly, null, org.id(), "DEPUTY_ADMIN", MANAGE_VOTES);
        makeOrgDeputy(orgDeputyNotificationOnly);
        MembershipTestHelper.assignPermissionGroup(em, orgDeputyNotificationOnly, null, org.id(), "DEPUTY_ADMIN", SEND_NOTIFICATION);
        em.flush();
        em.clear();

        // 組織の DTO で canManageConfirmable に scopeAdminOrDeputy（や canCreateVoteSession）を取り違えて渡すと赤になる
        assertKeys("organizations", org.slug(), orgDeputyPlain, keys(false, false, true, false),
                "組織 委任なしの D（既定付与なし）");
        assertKeys("organizations", org.slug(), orgDeputyVotesOnly, keys(false, true, true, false),
                "組織 MANAGE_VOTES だけの D（既定付与なし）");
        assertKeys("organizations", org.slug(), orgDeputyNotificationOnly, keys(false, false, true, true),
                "組織 SEND_NOTIFICATION を委任された D（既定付与なし）");
        for (long actor : new long[] {orgDeputyPlain, orgDeputyVotesOnly, orgDeputyNotificationOnly}) {
            assertThat(me("organizations", org.slug(), actor).path("canManageConfirmable").asBoolean())
                    .as("actor=%d: 確認通知の門と一致（既定付与なし）", actor)
                    .isEqualTo(accessControlService.hasAdminOrPermissionInScope(actor, org.id(), "ORGANIZATION", SEND_NOTIFICATION));
        }
    }

    @Test
    @DisplayName("キー照合: 閲覧上限の超過（非公開チームで在籍を失ってロールだけ残った ADMIN）は canManageConfirmable も false")
    void 閲覧上限の超過() throws Exception {
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", team.id()).executeUpdate();
        long roleOnlyAdmin = newUser();
        MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", team.id(), null);
        em.flush();
        em.clear();

        assertKeys("teams", team.slug(), roleOnlyAdmin, keys(false, false, false, false),
                "非公開チームでロールだけ残った ADMIN（閲覧上限の超過）");
    }

    // =====================================================================
    // ヘルパ
    // =====================================================================

    private void makeOrgDeputy(long userId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, org.id(), RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, "DEPUTY_ADMIN", null, org.id());
    }

    /** 「DEPUTY_ADMIN の SEND_NOTIFICATION 既定付与を外した」状態（V216 の 3 の行を消す）。 */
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
