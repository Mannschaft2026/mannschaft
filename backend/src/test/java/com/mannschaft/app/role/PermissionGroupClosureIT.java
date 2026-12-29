package com.mannschaft.app.role;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 S5c: 閉鎖中の権限グループ（AC-8 (1)〜(10) の一部、AC-17）。T3a で作り、T3b＋T11 で AC-8 (7)・(9) を足した。
 * 原則 (A) 保持（保存済みの範囲外の紐付け・割当は消さない）と (B) 新規の実効を生まない（範囲外を新しく選ぶ操作は 403）。
 * T3b＋T11 以降、閉鎖中の GET・応答・カタログは範囲外の名前を返さず、更新は表示版ヘッダが必須（本試験は FE と同じく
 * いまの版を添える）。閉鎖の版の更新では、保存済みの範囲外の紐付けをサーバーが合成して残す。
 */
@Transactional
@ExtendedScopeClosed
@DisplayName("閉鎖中の権限グループ（A4-7 S5c・S18・AC-8・AC-17）")
class PermissionGroupClosureIT extends AbstractPermissionScopeIT {

    private static final String T = "a47t3a-pgc-t";
    private static final String O = "a47t3a-pgc-o";

    @Autowired
    private AccessControlService accessControlService;

    private Long teamId;
    private Long orgId;
    private Long adminId;
    private Long deputyId;
    private Long otherAdminId;
    private Long orgAdminId;
    private Long sched;
    private Long posts;
    private Long shifts;
    private Long files;
    /** いまの表示版（テストは閉鎖で始まる。{@link #setOpen(boolean)} で追従する）。 */
    private String view = "CLOSED";

    @BeforeEach
    void setUp() {
        teamId = team(T);
        orgId = organization(O);
        Long otherTeam = team("a47t3a-pgc-x");
        adminId = admin(926_121_831L, ScopeType.TEAM, teamId);
        deputyId = deputy(926_121_832L, ScopeType.TEAM, teamId);
        otherAdminId = admin(926_121_833L, ScopeType.TEAM, otherTeam);
        orgAdminId = admin(926_121_834L, ScopeType.ORGANIZATION, orgId);
        sched = permission("MANAGE_SCHEDULES");
        posts = permission("MANAGE_POSTS");
        shifts = permission("MANAGE_SHIFTS");
        files = permission("MANAGE_FILES");
        flushAndClear();
    }

    private MvcResult perform(MockHttpServletRequestBuilder builder, Long actor) throws Exception {
        return mockMvc.perform(builder.with(as(actor))).andReturn();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, String body) {
        return builder.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String groupUrl(Long groupId) {
        return "/api/v1/teams/" + T + "/permission-groups/" + groupId;
    }

    /**
     * 権限グループの更新（team PATCH）。T3b＋T11 で表示版ヘッダが必須になったので、FE と同じく取得時の版（いまの開閉）を添える。
     * 開閉をまたぐ保存（409）とヘッダなし（400）は {@code PermissionGroupScopeViewIT} が扱う。
     */
    private MockHttpServletRequestBuilder groupPatch(Long groupId, String body) {
        return json(patch(groupUrl(groupId)), body).header(HEADER, view);
    }

    @Override
    protected void setOpen(boolean open) {
        super.setOpen(open);
        view = open ? "OPEN" : "CLOSED";
    }

    private void assertForbiddenByClosure(MvcResult r, String label) throws Exception {
        assertThat(r.getResponse().getStatus()).as(label + " " + r.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(errorCode(r)).as(label).isEqualTo("FEATURE_GATE_001");
    }

    // ── AC-8 (1) 作成 ──

    @Test
    @DisplayName("AC-8 (1): 範囲外 ID を含む作成は 403（team・org・admin）。範囲内だけなら 201")
    void 作成() throws Exception {
        assertForbiddenByClosure(perform(json(post("/api/v1/teams/" + T + "/permission-groups"),
                groupJson("新", "DEPUTY_ADMIN", sched, shifts)), adminId), "team");
        assertForbiddenByClosure(perform(json(post("/api/v1/organizations/" + O + "/permission-groups"),
                groupJson("新", "DEPUTY_ADMIN", sched, shifts)), orgAdminId), "org");
        assertForbiddenByClosure(perform(json(post("/api/v1/admin/permission-groups").param("scopeType", "TEAM")
                .param("scopeId", teamId.toString()), groupJson("新", "DEPUTY_ADMIN", files)), adminId), "admin");
        em.clear();
        assertThat(countGroups("team_id", teamId)).isZero();
        assertThat(countGroups("organization_id", orgId)).isZero();

        MvcResult ok = perform(json(post("/api/v1/teams/" + T + "/permission-groups"),
                groupJson("範囲内", "DEPUTY_ADMIN", sched)), adminId);
        assertThat(ok.getResponse().getStatus()).isEqualTo(201);
        assertThat((Boolean) JsonPath.read(ok.getResponse().getContentAsString(), "$.data.restrictedByExtendedScope"))
                .isFalse();
    }

    // ── AC-8 (2) 更新（合成） ──

    @Test
    @DisplayName("AC-8 (2)・T3b＋T11: 閉鎖の版を添えた更新は、名前の隠れた範囲内の ID だけでも 200 で、保存済みの範囲外の紐付けをサーバーが合成して残す（409 にしない）。既存に無い範囲外 ID は 403")
    void 更新は範囲外を合成して残す() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_POSTS", "MANAGE_SHIFTS");
        flushAndClear();

        // 範囲内の ID だけ（FE は閉鎖中に範囲外の名前を受け取らないので、範囲外の ID を送れない）→ 200・範囲外は残る
        MvcResult inOnly = perform(groupPatch(g, groupJson("混在", "DEPUTY_ADMIN", posts)), adminId);
        assertThat(inOnly.getResponse().getStatus()).as(inOnly.getResponse().getContentAsString()).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(inOnly.getResponse().getContentAsString(), "$.data.restrictedByExtendedScope"))
                .isTrue();
        List<String> returned = JsonPath.read(inOnly.getResponse().getContentAsString(), "$.data.permissions");
        assertThat(returned).as("AC-8 (7): 応答に範囲外の名前が無い").containsExactly("MANAGE_POSTS");
        List<String> retained = JsonPath.read(inOnly.getResponse().getContentAsString(), "$.data.retainedByExtendedScope");
        assertThat(retained).as("AC-8 (7): 範囲外の名前は別の欄にも出さない").isEmpty();
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_POSTS", "MANAGE_SHIFTS");

        // 範囲内の差し替えと名前の変更 → 200・範囲外は残る
        MvcResult replaced = perform(groupPatch(g, groupJson("混在2", "DEPUTY_ADMIN", sched)), adminId);
        assertThat(replaced.getResponse().getStatus()).as(replaced.getResponse().getContentAsString()).isEqualTo(200);
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");

        // 保存済みの範囲外 ID を送っても（古い本文の再送など）、合成で重なるだけなので 200・重複しない
        MvcResult withRetained = perform(groupPatch(g, groupJson("混在3", "DEPUTY_ADMIN", sched, posts, shifts)),
                adminId);
        assertThat(withRetained.getResponse().getStatus()).isEqualTo(200);
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_POSTS", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");

        // 既存に無い範囲外 ID を足す → 403・不変
        assertForbiddenByClosure(perform(groupPatch(g,
                groupJson("混在4", "DEPUTY_ADMIN", sched, posts, files)), adminId), "新しい範囲外");
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_POSTS", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
    }

    @Test
    @DisplayName("AC-8 (2): 取得時の版（OPEN）を添えた範囲内だけの保存は、合成の前に 409 FEATURE_GATE_002（開閉をまたぐ保存の検出が優先）")
    void 外す保存も版の不一致が先() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_POSTS", "MANAGE_SHIFTS");
        flushAndClear();
        MvcResult r = perform(json(patch(groupUrl(g)),
                groupJson("混在", "DEPUTY_ADMIN", posts)).header(HEADER, "OPEN"), adminId);
        assertThat(r.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(r)).isEqualTo("FEATURE_GATE_002");
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_POSTS", "MANAGE_SHIFTS");
    }

    @Test
    @DisplayName("AC-8 (2)・S18: 範囲外の権限だけのグループは、閉鎖中に選べる権限が 0 件。名前だけの変更（permissionIds が空）は 400（@NotEmpty）・DB 不変")
    void 範囲外だけのグループの名前変更() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "範囲外だけ", "DEPUTY_ADMIN", "MANAGE_SHIFTS");
        flushAndClear();
        MvcResult list = perform(get("/api/v1/teams/" + T + "/permission-groups"), adminId);
        List<List<String>> names = JsonPath.read(list.getResponse().getContentAsString(),
                "$.data[?(@.id == " + g + ")].permissions");
        assertThat(names).containsExactly(List.of());

        MvcResult r = perform(groupPatch(g, groupJson("範囲外だけ改", "DEPUTY_ADMIN")), adminId);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(400);
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_SHIFTS");
        assertThat(em.createNativeQuery("SELECT name FROM permission_groups WHERE id = :g").setParameter("g", g)
                .getSingleResult()).isEqualTo("範囲外だけ");
    }

    // ── AC-8 (7)・(9) 名前の絞り込みと再開 ──

    @Test
    @DisplayName("AC-8 (7): 閉鎖中は権限グループの GET（team・org・admin）・作成と複製の応答・カタログから範囲外の名前を除く。restrictedByExtendedScope は範囲外を含むグループだけ true")
    void 閉鎖中は範囲外の名前を返さない() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        Long inOnly = group(ScopeType.TEAM, teamId, "範囲内", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        Long orgMixed = group(ScopeType.ORGANIZATION, orgId, "組織混在", "DEPUTY_ADMIN", "MANAGE_POSTS", "MANAGE_FILES");
        flushAndClear();

        for (String[] route : List.of(
                new String[]{"team", "/api/v1/teams/" + T + "/permission-groups", adminId.toString(), mixed.toString()},
                new String[]{"org", "/api/v1/organizations/" + O + "/permission-groups", orgAdminId.toString(),
                        orgMixed.toString()},
                new String[]{"admin", "/api/v1/admin/permission-groups?scopeType=TEAM&scopeId=" + teamId,
                        adminId.toString(), mixed.toString()})) {
            MvcResult r = perform(get(route[1]), Long.valueOf(route[2]));
            assertThat(r.getResponse().getStatus()).as(route[0]).isEqualTo(200);
            assertThat(r.getResponse().getHeader(HEADER)).isEqualTo("CLOSED");
            String body = r.getResponse().getContentAsString();
            List<String> all = JsonPath.read(body, "$.data[*].permissions[*]");
            assertThat(all).as(route[0] + " 範囲外の名前が無い").isNotEmpty()
                    .noneMatch(PermissionExtendedScope::isOutOfScope);
            List<String> retained = JsonPath.read(body, "$.data[*].retainedByExtendedScope[*]");
            assertThat(retained).as(route[0]).isEmpty();
            List<Boolean> restricted = JsonPath.read(body, "$.data[?(@.id == " + route[3] + ")].restrictedByExtendedScope");
            assertThat(restricted).as(route[0] + " 範囲外を含むグループ").containsExactly(true);
        }
        List<Boolean> plain = JsonPath.read(perform(get("/api/v1/teams/" + T + "/permission-groups"), adminId)
                .getResponse().getContentAsString(), "$.data[?(@.id == " + inOnly + ")].restrictedByExtendedScope");
        assertThat(plain).containsExactly(false);

        MvcResult catalog = perform(get("/api/v1/permissions").param("scopeType", "TEAM").param("scopeId", teamId.toString()), adminId);
        assertThat(catalog.getResponse().getStatus()).isEqualTo(200);
        assertThat(catalog.getResponse().getHeader(HEADER)).isEqualTo("CLOSED");
        List<String> catalogNames = JsonPath.read(catalog.getResponse().getContentAsString(), "$.data[*].name");
        assertThat(catalogNames).as("カタログに範囲外の権限が無い（選べない）")
                .contains("MANAGE_SCHEDULES", "MANAGE_POSTS").noneMatch(PermissionExtendedScope::isOutOfScope);
    }

    @Test
    @DisplayName("AC-8 (9): 閉鎖中に範囲内だけで保存した後に再開すると、非表示だった権限がそのまま GET とカタログに見える")
    void 再開すると見える() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_POSTS", "MANAGE_SHIFTS");
        flushAndClear();
        assertThat(perform(groupPatch(g, groupJson("混在改", "DEPUTY_ADMIN", sched)), adminId)
                .getResponse().getStatus()).isEqualTo(200);
        flushAndClear();

        setOpen(true);
        MvcResult r = perform(get("/api/v1/teams/" + T + "/permission-groups"), adminId);
        assertThat(r.getResponse().getHeader(HEADER)).isEqualTo("OPEN");
        List<List<String>> names = JsonPath.read(r.getResponse().getContentAsString(),
                "$.data[?(@.id == " + g + ")].permissions");
        assertThat(names).hasSize(1);
        assertThat(names.get(0)).containsExactlyInAnyOrder("MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        List<Boolean> restricted = JsonPath.read(r.getResponse().getContentAsString(),
                "$.data[?(@.id == " + g + ")].restrictedByExtendedScope");
        assertThat(restricted).containsExactly(false);
        List<String> catalogNames = JsonPath.read(perform(get("/api/v1/permissions").param("scopeType", "TEAM").param("scopeId", teamId.toString()), adminId)
                .getResponse().getContentAsString(), "$.data[*].name");
        assertThat(catalogNames).contains("MANAGE_SHIFTS", "MANAGE_FILES");
    }

    // ── AC-8 (3) 対象ロールの変更 ──

    @Test
    @DisplayName("AC-8 (3): 範囲外を含むグループの対象ロール変更は 403。範囲内だけのグループは可")
    void 対象ロールの変更() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        Long inOnly = group(ScopeType.TEAM, teamId, "範囲内", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        flushAndClear();
        assertForbiddenByClosure(perform(groupPatch(mixed,
                groupJson("混在", "MEMBER", sched)), adminId), "混在のロール変更");
        em.clear();
        assertThat(targetRoleOf(mixed)).isEqualTo("DEPUTY_ADMIN");
        assertThat(groupPermissionNames(mixed)).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");

        MvcResult ok = perform(groupPatch(inOnly,
                groupJson("範囲内", "MEMBER", sched)), adminId);
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        em.clear();
        assertThat(targetRoleOf(inOnly)).isEqualTo("MEMBER");
    }

    // ── AC-8 (4) 複製 ──

    @Test
    @DisplayName("AC-8 (4): 範囲外を含むグループの複製は 403。範囲内だけなら 201")
    void 複製() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        Long inOnly = group(ScopeType.TEAM, teamId, "範囲内", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        flushAndClear();
        assertForbiddenByClosure(perform(post("/api/v1/admin/permission-groups/" + mixed + "/duplicate"), adminId),
                "混在の複製");
        em.clear();
        assertThat(countGroups("team_id", teamId)).isEqualTo(2);
        assertThat(perform(post("/api/v1/admin/permission-groups/" + inOnly + "/duplicate"), adminId)
                .getResponse().getStatus()).isEqualTo(201);
    }

    // ── AC-8 (5) 割当（全件指定） ──

    @Test
    @DisplayName("AC-8 (5): 範囲外を含むグループの新規割当は 403。既に付いているものは残し、外すこともできる（team・org）")
    void 全件指定の割当() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        Long mixed2 = group(ScopeType.TEAM, teamId, "混在2", "DEPUTY_ADMIN", "MANAGE_FILES");
        Long inOnly = group(ScopeType.TEAM, teamId, "範囲内", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
        assign(deputyId, mixed, adminId);
        flushAndClear();
        String url = "/api/v1/teams/" + T + "/members/" + deputyId + "/permission-groups";

        assertForbiddenByClosure(perform(json(put(url), "{\"groupIds\":[" + ids(mixed, mixed2) + "]}"), adminId),
                "範囲外の新規割当");
        em.clear();
        assertThat(assignedGroupIds(deputyId)).containsExactly(mixed);

        MvcResult keep = perform(json(put(url), "{\"groupIds\":[" + ids(mixed, inOnly) + "]}"), adminId);
        assertThat(keep.getResponse().getStatus()).isEqualTo(200);
        em.clear();
        assertThat(assignedGroupIds(deputyId)).containsExactlyInAnyOrder(mixed, inOnly);

        MvcResult remove = perform(json(put(url), "{\"groupIds\":[]}"), adminId);
        assertThat(remove.getResponse().getStatus()).isEqualTo(200);
        em.clear();
        assertThat(assignedGroupIds(deputyId)).isEmpty();

        // org
        Long orgDeputy = deputy(926_121_835L, ScopeType.ORGANIZATION, orgId);
        Long orgMixed = group(ScopeType.ORGANIZATION, orgId, "組織混在", "DEPUTY_ADMIN", "MANAGE_SHIFTS");
        flushAndClear();
        assertForbiddenByClosure(perform(json(put("/api/v1/organizations/" + O + "/members/" + orgDeputy
                + "/permission-groups"), "{\"groupIds\":[" + orgMixed + "]}"), orgAdminId), "org の新規割当");
        em.clear();
        assertThat(assignedGroupIds(orgDeputy)).isEmpty();
    }

    // ── AC-8 (6) 既存の実効 ──

    @Test
    @DisplayName("AC-8 (6): 既存の割当の実効は変わらない（MANAGE_SHIFTS を持つ DEPUTY_ADMIN は PATCH /shift-settings を通る）")
    void 既存の実効は保持() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        assign(deputyId, mixed, adminId);
        Long plainDeputy = deputy(926_121_836L, ScopeType.TEAM, teamId);
        flushAndClear();
        MvcResult holder = perform(json(patch("/api/v1/teams/" + T + "/shift-settings"), "{}"), deputyId);
        assertThat(holder.getResponse().getStatus()).as(holder.getResponse().getContentAsString()).isEqualTo(200);
        MvcResult nonHolder = perform(json(patch("/api/v1/teams/" + T + "/shift-settings"), "{}"), plainDeputy);
        assertThat(nonHolder.getResponse().getStatus()).isEqualTo(403);
    }

    // ── AC-8 (8) 越境・ADMIN 専用・課金ガードが先 ──

    @Test
    @DisplayName("AC-8 (8): 越境は 404 ROLE_006、ADMIN 専用・課金権限は 403 COMMON_002 が閉鎖の 403 より先")
    void 越境とADMIN専用が先() throws Exception {
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        Long receipt = permission("RECEIPT_MANAGE");
        Long billing = permission("MANAGE_TEAM_BILLING");
        flushAndClear();
        MvcResult cross = perform(groupPatch(mixed,
                groupJson("x", "DEPUTY_ADMIN", sched, files)), otherAdminId);
        assertThat(cross.getResponse().getStatus()).isEqualTo(404);
        assertThat(errorCode(cross)).isEqualTo("ROLE_006");

        for (Long pid : List.of(receipt, billing)) {
            MvcResult r = perform(json(post("/api/v1/teams/" + T + "/permission-groups"),
                    groupJson("x", "DEPUTY_ADMIN", pid)), deputyId);
            assertThat(r.getResponse().getStatus()).isEqualTo(403);
            assertThat(errorCode(r)).isEqualTo("COMMON_002");
        }
        em.clear();
        assertThat(groupPermissionNames(mixed)).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");
    }

    // ── AC-8 (10) 開閉をまたぐ保存 ──

    @Test
    @DisplayName("AC-8 (10): 取得時の版（OPEN）を添えた作成・割当は 409（閉鎖の 403 より先）")
    void 版の不一致は409() throws Exception {
        MvcResult create = perform(json(post("/api/v1/teams/" + T + "/permission-groups"),
                groupJson("新", "DEPUTY_ADMIN", sched, shifts)).header(HEADER, "OPEN"), adminId);
        assertThat(create.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(create)).isEqualTo("FEATURE_GATE_002");
        Long mixed = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SHIFTS");
        flushAndClear();
        MvcResult assignResult = perform(json(put("/api/v1/teams/" + T + "/members/" + deputyId + "/permission-groups"),
                "{\"groupIds\":[" + mixed + "]}").header(HEADER, "OPEN"), adminId);
        assertThat(assignResult.getResponse().getStatus()).isEqualTo(409);
        em.clear();
        assertThat(assignedGroupIds(deputyId)).isEmpty();

        // 対象ユーザーが不在で空配列（何も変えずに成功で終える経路）でも、照合を飛ばさない。
        MvcResult absentEmpty = perform(json(put("/api/v1/teams/" + T + "/members/926121899/permission-groups"),
                "{\"groupIds\":[]}").header(HEADER, "OPEN"), adminId);
        assertThat(absentEmpty.getResponse().getStatus()).as(absentEmpty.getResponse().getContentAsString())
                .isEqualTo(409);
        assertThat(errorCode(absentEmpty)).isEqualTo("FEATURE_GATE_002");
    }

    // ── AC-17 既定権限への戻り ──

    @Nested
    @DisplayName("AC-17: 一致する割当を失った MEMBER は保存済みの既定権限に戻る（許容）")
    class FallbackToDefaults {

        private Long memberUnassign;
        private Long memberDelete;
        private Long memberRole;
        private Long gUnassign;
        private Long gDelete;
        private Long gRole;

        @BeforeEach
        void setUpMembers() {
            memberCeiling("MANAGE_SCHEDULES", true);
            memberCeiling("MANAGE_FILES", false);
            memberCeiling("MANAGE_POSTS", false);
            memberCeiling("VIEW_OWN_HOURLY_RATE", true);
            memberDefaultOverride("TEAM", teamId, "MANAGE_FILES", true);
            memberUnassign = member(926_121_841L, ScopeType.TEAM, teamId);
            memberDelete = member(926_121_842L, ScopeType.TEAM, teamId);
            memberRole = member(926_121_843L, ScopeType.TEAM, teamId);
            gUnassign = group(ScopeType.TEAM, teamId, "M解除", "MEMBER", "MANAGE_POSTS");
            gDelete = group(ScopeType.TEAM, teamId, "M削除", "MEMBER", "MANAGE_POSTS");
            gRole = group(ScopeType.TEAM, teamId, "Mロール", "MEMBER", "MANAGE_POSTS");
            assign(memberUnassign, gUnassign, adminId);
            assign(memberDelete, gDelete, adminId);
            assign(memberRole, gRole, adminId);
            flushAndClear();
        }

        private List<String> myPermissions(String scopePath, Long userId) throws Exception {
            MvcResult r = perform(get(scopePath + "/me/permissions"), userId);
            assertThat(r.getResponse().getStatus()).isEqualTo(200);
            return JsonPath.read(r.getResponse().getContentAsString(), "$.data.permissions");
        }

        @Test
        @DisplayName("解除・削除・ロール変更の後、/me/permissions に MANAGE_FILES・VIEW_OWN_HOURLY_RATE が返る")
        void 解除削除ロール変更で既定に戻る() throws Exception {
            for (Long m : List.of(memberUnassign, memberDelete, memberRole)) {
                assertThat(myPermissions("/api/v1/teams/" + T, m)).as("グループ由来の間は既定に戻らない")
                        .contains("MANAGE_POSTS").doesNotContain("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
            }
            assertThat(perform(json(put("/api/v1/teams/" + T + "/members/" + memberUnassign + "/permission-groups"),
                    "{\"groupIds\":[]}"), adminId).getResponse().getStatus()).isEqualTo(200);
            assertThat(perform(delete("/api/v1/teams/" + T + "/permission-groups/" + gDelete), adminId)
                    .getResponse().getStatus()).isEqualTo(204);
            assertThat(perform(groupPatch(gRole,
                    groupJson("Mロール", "DEPUTY_ADMIN", posts)), adminId).getResponse().getStatus()).isEqualTo(200);
            flushAndClear();
            for (Long m : List.of(memberUnassign, memberDelete, memberRole)) {
                assertThat(myPermissions("/api/v1/teams/" + T, m)).as("既定権限に戻る（許容・名前が返る）")
                        .contains("MANAGE_SCHEDULES", "MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
            }
        }

        @Test
        @DisplayName("組織でも同じ: 解除の後、組織の /me/permissions に 2 権限の名前が返る")
        void 組織でも既定に戻る() throws Exception {
            Long orgMember = member(926_121_844L, ScopeType.ORGANIZATION, orgId);
            memberDefaultOverride("ORGANIZATION", orgId, "MANAGE_FILES", true);
            Long g = group(ScopeType.ORGANIZATION, orgId, "組織M", "MEMBER", "MANAGE_POSTS");
            assign(orgMember, g, orgAdminId);
            flushAndClear();
            assertThat(myPermissions("/api/v1/organizations/" + O, orgMember)).doesNotContain("MANAGE_FILES");
            assertThat(perform(json(put("/api/v1/organizations/" + O + "/members/" + orgMember + "/permission-groups"),
                    "{\"groupIds\":[]}"), orgAdminId).getResponse().getStatus()).isEqualTo(200);
            flushAndClear();
            assertThat(myPermissions("/api/v1/organizations/" + O, orgMember))
                    .contains("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
        }

        @Test
        @DisplayName("2 権限の有無だけが違う 2 人の MEMBER で、範囲内の全権限の認可判定が同じ")
        void 二権限だけが違う二人で範囲内の認可が同じ() throws Exception {
            Long with = member(926_121_845L, ScopeType.TEAM, teamId);
            Long without = member(926_121_846L, ScopeType.TEAM, teamId);
            Long gWith = group(ScopeType.TEAM, teamId, "2権限あり", "MEMBER",
                    "MANAGE_SCHEDULES", "MANAGE_POSTS", "MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
            Long gWithout = group(ScopeType.TEAM, teamId, "2権限なし", "MEMBER", "MANAGE_SCHEDULES", "MANAGE_POSTS");
            assign(with, gWith, adminId);
            assign(without, gWithout, adminId);
            flushAndClear();
            List<String> a = myPermissions("/api/v1/teams/" + T, with);
            List<String> b = myPermissions("/api/v1/teams/" + T, without);
            assertThat(a).contains("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
            assertThat(b).doesNotContain("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");
            for (String name : PermissionExtendedScope.IN_SCOPE) {
                assertThat(accessControlService.hasPermission(with, teamId, "TEAM", name))
                        .as("範囲内の権限 %s の判定", name)
                        .isEqualTo(accessControlService.hasPermission(without, teamId, "TEAM", name));
                assertThat(accessControlService.hasAdminOrPermissionInScope(with, teamId, "TEAM", name))
                        .isEqualTo(accessControlService.hasAdminOrPermissionInScope(without, teamId, "TEAM", name));
            }
        }

        @Test
        @DisplayName("DEPUTY_ADMIN は解除で範囲外の実効が増えない")
        void DEPUTYは増えない() throws Exception {
            Long mixed = group(ScopeType.TEAM, teamId, "D混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
            assign(deputyId, mixed, adminId);
            flushAndClear();
            assertThat(perform(json(put("/api/v1/teams/" + T + "/members/" + deputyId + "/permission-groups"),
                    "{\"groupIds\":[]}"), adminId).getResponse().getStatus()).isEqualTo(200);
            flushAndClear();
            List<String> after = myPermissions("/api/v1/teams/" + T, deputyId);
            assertThat(after.stream().filter(PermissionExtendedScope::isOutOfScope).toList()).isEmpty();
        }
    }

    // ── 開放中は従来どおり ──

    @Test
    @DisplayName("閉鎖中: 要求の中の同じ権限 ID の重複は合成の前に 404 ROLE_007（作成と同じ応答・DB 不変）。保存済みの範囲外と重なるだけなら重複を除いて 200")
    void 閉鎖中の重複ID() throws Exception {
        Long g = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_SCHEDULES", "MANAGE_SHIFTS");
        flushAndClear();
        MvcResult dup = perform(groupPatch(g,
                groupJson("混在", "DEPUTY_ADMIN", posts, posts)), adminId);
        assertThat(dup.getResponse().getStatus()).as(dup.getResponse().getContentAsString()).isEqualTo(404);
        assertThat(errorCode(dup)).isEqualTo("ROLE_007");
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");

        // 保存済みの範囲外（MANAGE_SHIFTS）を要求にも含めた場合は、合成で重なるだけなので重複を除いて保存する
        MvcResult overlap = perform(groupPatch(g,
                groupJson("混在", "DEPUTY_ADMIN", sched, shifts)), adminId);
        assertThat(overlap.getResponse().getStatus()).as(overlap.getResponse().getContentAsString()).isEqualTo(200);
        em.clear();
        assertThat(groupPermissionNames(g)).containsExactly("MANAGE_SCHEDULES", "MANAGE_SHIFTS");
    }

    @Nested
    @DisplayName("開放中")
    class OpenState {

        @Test
        @DisplayName("開放中は範囲外を含む作成・対象ロールの変更・複製・割当が従来どおり通り、restrictedByExtendedScope は false")
        void 開放中は従来どおり() throws Exception {
            setOpen(true);
            MvcResult create = perform(json(post("/api/v1/teams/" + T + "/permission-groups"),
                    groupJson("新", "DEPUTY_ADMIN", sched, shifts)), adminId);
            assertThat(create.getResponse().getStatus()).isEqualTo(201);
            Map<String, Object> data = JsonPath.read(create.getResponse().getContentAsString(), "$.data");
            assertThat(data.get("restrictedByExtendedScope")).isEqualTo(false);
            Long g = ((Number) data.get("id")).longValue();
            assertThat(perform(post("/api/v1/admin/permission-groups/" + g + "/duplicate"), adminId)
                    .getResponse().getStatus()).isEqualTo(201);
            assertThat(perform(json(put("/api/v1/teams/" + T + "/members/" + deputyId + "/permission-groups"),
                    "{\"groupIds\":[" + g + "]}"), adminId).getResponse().getStatus()).isEqualTo(200);
            assertThat(perform(groupPatch(g,
                    groupJson("新", "DEPUTY_ADMIN", sched)), adminId).getResponse().getStatus()).isEqualTo(200);
            em.clear();
            assertThat(groupPermissionNames(g)).as("開放中は送ったとおり（範囲外も外せる）").containsExactly("MANAGE_SCHEDULES");
        }

        @Test
        @DisplayName("開放中は範囲外の権限を外す保存が従来どおり 200 で外れ、retainedByExtendedScope は空")
        void 開放中は範囲外を外せる() throws Exception {
            setOpen(true);
            Long g = group(ScopeType.TEAM, teamId, "混在", "DEPUTY_ADMIN", "MANAGE_POSTS", "MANAGE_SHIFTS");
            flushAndClear();
            MvcResult r = perform(groupPatch(g,
                    groupJson("混在", "DEPUTY_ADMIN", posts)), adminId);
            assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
            List<String> retained = JsonPath.read(r.getResponse().getContentAsString(), "$.data.retainedByExtendedScope");
            assertThat(retained).isEmpty();
            em.clear();
            assertThat(groupPermissionNames(g)).containsExactly("MANAGE_POSTS");
        }

        @Test
        @DisplayName("開放中も、要求の中の同じ権限 ID の重複は 404 ROLE_007（DB 不変。作成と同じ）")
        void 開放中の重複ID() throws Exception {
            setOpen(true);
            Long g = group(ScopeType.TEAM, teamId, "範囲内", "DEPUTY_ADMIN", "MANAGE_SCHEDULES");
            flushAndClear();
            MvcResult dup = perform(groupPatch(g,
                    groupJson("範囲内", "DEPUTY_ADMIN", posts, posts)), adminId);
            assertThat(dup.getResponse().getStatus()).as(dup.getResponse().getContentAsString()).isEqualTo(404);
            assertThat(errorCode(dup)).isEqualTo("ROLE_007");
            em.clear();
            assertThat(groupPermissionNames(g)).containsExactly("MANAGE_SCHEDULES");
        }
    }
}
