package com.mannschaft.app.template;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.template.service.TemplateService;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 試練（陣 A4-7 T1・S3）: 閉鎖中のモジュール（AC-1・AC-2・AC-4・AC-5）。
 *
 * <ul>
 *   <li>読み取り（AC-1）: 閉鎖中は {@code /modules}・{@code /modules/catalog} の {@code modules}・{@code /api/v1/modules}・
 *       {@code /api/v1/templates} の 3 本・旧 GET から範囲外の slug を除く。単件の範囲外は 403 {@code FEATURE_GATE_001}。
 *       冷えたキャッシュでのテンプレート一覧は SQL 3 本以下。</li>
 *   <li>切替（AC-2）: 新 PATCH・旧 PUT・テンプレート適用は ADMIN 限定＋在籍確認。パスと本文の ID の不一致は 400。
 *       閉鎖中の範囲外は有効化・無効化とも 403 で、DB は変えない。他テナント・非所属は閉鎖より先に既存の 403。</li>
 *   <li>キャッシュ（AC-4）: 7 つのキャッシュを温めたまま開閉しても直後から追従し、ON に戻ると再び出る。</li>
 *   <li>件数（AC-5）: {@code enabledCount}・{@code planLimit} と上限の強制は開閉で変わらない（閉鎖中も非表示の分を数える）。</li>
 * </ul>
 */
@Transactional
@Isolated
@DisplayName("閉鎖中のモジュール（A4-7 T1 / S3・AC-1・AC-2・AC-4・AC-5）")
class ModuleExtendedScopeClosureIT extends AbstractModuleScopeIT {

    private static final String T = "a47t1-mc-t";
    private static final String O = "a47t1-mc-o";

    @Autowired
    private TemplateService templateService;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long adminId;
    private Long deputyId;
    private Long memberId;
    private Long roleOnlyAdminId;
    private Long otherAdminId;
    private Long orgAdminId;
    private Long orgDeputyId;
    private Long orgRoleOnlyAdminId;

    private Long gallery;   // 範囲内 OPTIONAL
    private Long shift;     // 範囲外 OPTIONAL
    private Long unknown;   // 表に無い OPTIONAL（閉鎖中は fail-closed）
    private Long schedule;  // 範囲内 DEFAULT
    private Long files;     // 範囲外 DEFAULT
    private Long templateId;

    @BeforeEach
    void setUp() {
        clearModuleCaches();
        teamId = team(T);
        otherTeamId = team("a47t1-mc-x");
        orgId = organization(O);
        adminId = admin(926_171_101L, ScopeType.TEAM, teamId);
        deputyId = deputy(926_171_102L, ScopeType.TEAM, teamId);
        memberId = member(926_171_103L, ScopeType.TEAM, teamId);
        roleOnlyAdminId = adminRoleOnly(926_171_104L, ScopeType.TEAM, teamId);
        otherAdminId = admin(926_171_105L, ScopeType.TEAM, otherTeamId);
        orgAdminId = admin(926_171_106L, ScopeType.ORGANIZATION, orgId);
        orgDeputyId = deputy(926_171_107L, ScopeType.ORGANIZATION, orgId);
        orgRoleOnlyAdminId = adminRoleOnly(926_171_108L, ScopeType.ORGANIZATION, orgId);

        gallery = optionalModule("gallery", 34);
        shift = optionalModule("shift", 35);
        unknown = optionalModule("a47t1-unknown-module", 99);
        schedule = defaultModule("schedule", 15);
        files = defaultModule("file_sharing", 8);
        recommend(gallery, shift);
        recommend(gallery, schedule);
        enableForTeam(teamId, gallery);
        enableForTeam(teamId, shift);
        enableForOrganization(orgId, gallery);
        enableForOrganization(orgId, shift);
        templateId = template("a47t1-mc-template", gallery, shift, schedule);
        flushAndClear();
    }

    private MvcResult perform(MockHttpServletRequestBuilder builder, Long actor) throws Exception {
        return mockMvc.perform(builder.with(as(actor))).andReturn();
    }

    private MvcResult toggle(String path, Long actor, Long bodyModuleId, boolean enabled) throws Exception {
        return perform(patch(path).contentType(MediaType.APPLICATION_JSON).content(toggleJson(bodyModuleId, enabled)), actor);
    }

    private MvcResult legacyPut(String path, Long actor, Long bodyModuleId, boolean enabled) throws Exception {
        return perform(put(path).contentType(MediaType.APPLICATION_JSON).content(toggleJson(bodyModuleId, enabled)), actor);
    }

    private static List<String> slugs(MvcResult r, String jsonPath) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return JsonPath.read(r.getResponse().getContentAsString(), jsonPath);
    }

    private static void assertStatus(MvcResult r, int status, String code, String label) throws Exception {
        assertThat(r.getResponse().getStatus()).as(label + " " + r.getResponse().getContentAsString()).isEqualTo(status);
        if (code != null) {
            assertThat(errorCode(r)).as(label).isEqualTo(code);
        }
    }

    // ───────────────────────── AC-1 読み取り ─────────────────────────

    @Nested
    @DisplayName("AC-1 読み取り")
    class Reads {

        @Test
        @DisplayName("閉鎖中: team・org の /modules と /modules/catalog から範囲外と表に無い slug を除く。enabledCount・planLimit は変えない")
        void 閉鎖中のスコープの一覧() throws Exception {
            setOpen(false);
            assertThat(slugs(perform(get("/api/v1/teams/" + T + "/modules"), memberId), "$.data[*].moduleSlug"))
                    .contains("gallery", "schedule").doesNotContain("shift", "file_sharing", "a47t1-unknown-module");
            MvcResult catalog = perform(get("/api/v1/teams/" + T + "/modules/catalog"), memberId);
            assertThat(slugs(catalog, "$.data.modules[*].slug"))
                    .contains("gallery").doesNotContain("shift", "a47t1-unknown-module");
            assertThat((Integer) JsonPath.read(catalog.getResponse().getContentAsString(), "$.data.enabledCount"))
                    .as("X は非表示の分（shift）も数える（AC-5・Q5）").isEqualTo(2);
            assertThat((Integer) JsonPath.read(catalog.getResponse().getContentAsString(), "$.data.planLimit")).isEqualTo(10);

            assertThat(slugs(perform(get("/api/v1/organizations/" + O + "/modules"), orgAdminId), "$.data[*].moduleSlug"))
                    .contains("gallery", "schedule").doesNotContain("shift", "file_sharing", "a47t1-unknown-module");
            MvcResult orgCatalog = perform(get("/api/v1/organizations/" + O + "/modules/catalog"), orgAdminId);
            assertThat(slugs(orgCatalog, "$.data.modules[*].slug")).contains("gallery").doesNotContain("shift");
            assertThat((Integer) JsonPath.read(orgCatalog.getResponse().getContentAsString(), "$.data.enabledCount"))
                    .isEqualTo(2);
        }

        @Test
        @DisplayName("閉鎖中: /api/v1/modules とその推奨・テンプレート 3 本・旧 GET に範囲外の slug が 0 件。moduleCount は一覧と一致")
        void 閉鎖中のカタログとテンプレート() throws Exception {
            setOpen(false);
            List<String> catalog = slugs(perform(get("/api/v1/modules"), memberId), "$.data[*].slug");
            assertThat(catalog).contains("gallery").doesNotContain("shift", "a47t1-unknown-module");
            assertThat(catalog).as("閉鎖中のカタログは範囲内の slug だけ")
                    .allSatisfy(s -> assertThat(ModuleExtendedScope.IN_SCOPE).containsKey(s));
            List<String> recs = slugs(perform(get("/api/v1/modules"), memberId),
                    "$.data[?(@.slug == 'gallery')].recommendations[*].slug");
            assertThat(recs).contains("schedule").doesNotContain("shift");

            MvcResult templates = perform(get("/api/v1/templates"), memberId);
            List<Integer> counts = JsonPath.read(templates.getResponse().getContentAsString(),
                    "$.data[?(@.id == " + templateId + ")].moduleCount");
            assertThat(counts).as("範囲外の shift を除いた件数").containsExactly(2);
            assertThat(slugs(perform(get("/api/v1/templates/" + templateId), memberId), "$.data.modules[*].slug"))
                    .containsExactlyInAnyOrder("gallery", "schedule");
            assertThat(slugs(perform(get("/api/v1/templates/" + templateId + "/modules"), memberId), "$.data[*].slug"))
                    .containsExactlyInAnyOrder("gallery", "schedule");

            // 旧 GET（FE からは呼ばれていない）
            List<String> legacyTeam = slugs(perform(get("/api/v1/teams/" + teamId + "/admin/modules"), adminId),
                    "$.data[*].moduleId");
            assertThat(legacyTeam).contains(String.valueOf(gallery))
                    .doesNotContain(String.valueOf(shift), String.valueOf(files));
            List<String> legacyOrg = slugs(perform(get("/api/v1/organizations/" + orgId + "/admin/modules"), orgAdminId),
                    "$.data[*].moduleId");
            assertThat(legacyOrg).contains(String.valueOf(gallery))
                    .doesNotContain(String.valueOf(shift), String.valueOf(unknown));
        }

        @Test
        @DisplayName("閉鎖中: 範囲外モジュールの単件 GET は 403 FEATURE_GATE_001、範囲内は 200（推奨から範囲外を除く）")
        void 閉鎖中の単件() throws Exception {
            setOpen(false);
            assertStatus(perform(get("/api/v1/modules/" + shift), memberId), 403, "FEATURE_GATE_001", "範囲外の単件");
            assertStatus(perform(get("/api/v1/modules/" + unknown), memberId), 403, "FEATURE_GATE_001", "表に無い単件");
            assertThat(slugs(perform(get("/api/v1/modules/" + gallery), memberId), "$.data.recommendations[*].slug"))
                    .containsExactly("schedule");
            assertStatus(perform(get("/api/v1/modules/987654321"), memberId), 404, "TMPL_002", "不存在は従来どおり 404");
        }

        @Test
        @DisplayName("開放中は現状どおり（範囲外も表に無い slug も出る。単件も 200）")
        void 開放中は現状どおり() throws Exception {
            assertThat(slugs(perform(get("/api/v1/teams/" + T + "/modules"), memberId), "$.data[*].moduleSlug"))
                    .contains("gallery", "shift", "schedule", "file_sharing");
            assertThat(slugs(perform(get("/api/v1/teams/" + T + "/modules/catalog"), memberId), "$.data.modules[*].slug"))
                    .contains("gallery", "shift", "a47t1-unknown-module");
            assertThat(slugs(perform(get("/api/v1/modules"), memberId), "$.data[*].slug")).contains("shift");
            assertStatus(perform(get("/api/v1/modules/" + shift), memberId), 200, null, "開放中の単件");
            List<Integer> counts = JsonPath.read(perform(get("/api/v1/templates"), memberId).getResponse()
                    .getContentAsString(), "$.data[?(@.id == " + templateId + ")].moduleCount");
            assertThat(counts).containsExactly(3);
        }

        @Test
        @DisplayName("冷えたキャッシュでのテンプレート一覧の生成は SQL 3 本以下（テンプレート・構成・モジュール定義を一括で読む）")
        void テンプレート一覧のSQL数() {
            for (int i = 0; i < 4; i++) {
                template("a47t1-mc-sql-" + i, gallery, shift);
            }
            flushAndClear();
            Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
            boolean originallyEnabled = stats.isStatisticsEnabled();
            long prepared;
            try {
                clearModuleCaches();
                stats.setStatisticsEnabled(true);
                stats.clear();
                templateService.getTemplates();
                prepared = stats.getPrepareStatementCount();
            } finally {
                stats.setStatisticsEnabled(originallyEnabled);
            }
            assertThat(prepared).as("冷えたキャッシュの GET /api/v1/templates の SQL 数").isLessThanOrEqualTo(3);
        }

        @Test
        @DisplayName("旧形式のキャッシュ値（旧名 templates の List<TemplateSummaryResponse>）が残っていても、一覧は 200 で正しい件数を返す")
        void 旧形式のキャッシュ値が残っていても壊れない() throws Exception {
            org.springframework.cache.Cache legacy = cacheManager.getCache("templates");
            assertThat(legacy).as("前提: 旧名のキャッシュを作れる").isNotNull();
            assertThat(TemplateService.TEMPLATE_CATALOG_CACHE).as("値の形を変えたので旧名と分ける").isNotEqualTo("templates");
            try {
                clearModuleCaches();
                // 展開の直後に Redis に残る旧形式の値を、旧名・旧キー（引数なしの SimpleKey.EMPTY）で再現する。
                legacy.put(org.springframework.cache.interceptor.SimpleKey.EMPTY, new java.util.ArrayList<>(List.of(
                        new com.mannschaft.app.template.dto.TemplateSummaryResponse(
                                templateId, "旧形式", "a47t1-legacy", "SPORTS", 99))));
                for (boolean open : new boolean[]{false, true}) {
                    setOpen(open);
                    MvcResult r = perform(get("/api/v1/templates"), memberId);
                    assertThat(r.getResponse().getStatus()).as("open=" + open).isEqualTo(200);
                    List<Integer> counts = JsonPath.read(r.getResponse().getContentAsString(),
                            "$.data[?(@.id == " + templateId + ")].moduleCount");
                    assertThat(counts).as("旧形式の値（99）ではなく実データの件数。open=" + open)
                            .containsExactly(open ? 3 : 2);
                }
            } finally {
                legacy.clear();
            }
        }
    }

    // ───────────────────────── AC-4 キャッシュの追従 ─────────────────────────

    @Test
    @DisplayName("AC-4: 7 つのキャッシュを温めた状態で OFF→ON→OFF と切り替えても直後から追従し、ON に戻ると範囲外が再び出る")
    void キャッシュを温めたまま開閉に追従する() throws Exception {
        // 開放中に 7 つを温める
        perform(get("/api/v1/modules"), memberId);
        perform(get("/api/v1/modules/" + shift), memberId);
        perform(get("/api/v1/teams/" + T + "/modules"), memberId);
        perform(get("/api/v1/organizations/" + O + "/modules"), orgAdminId);
        perform(get("/api/v1/templates"), memberId);
        perform(get("/api/v1/templates/" + templateId), memberId);
        perform(get("/api/v1/templates/" + templateId + "/modules"), memberId);
        for (String name : MODULE_CACHES) {
            assertThat(cacheManager.getCache(name)).as("前提: キャッシュ " + name + " がある").isNotNull();
        }

        setOpen(false);
        assertClosedView();
        setOpen(true);
        assertThat(slugs(perform(get("/api/v1/modules"), memberId), "$.data[*].slug")).contains("shift");
        assertStatus(perform(get("/api/v1/modules/" + shift), memberId), 200, null, "ON に戻ると単件も見える");
        assertThat(slugs(perform(get("/api/v1/teams/" + T + "/modules"), memberId), "$.data[*].moduleSlug"))
                .as("閉鎖前に有効だった範囲外は、ON に戻ると再び出る").contains("shift", "file_sharing");
        assertThat(slugs(perform(get("/api/v1/organizations/" + O + "/modules"), orgAdminId), "$.data[*].moduleSlug"))
                .contains("shift");
        assertThat(slugs(perform(get("/api/v1/templates/" + templateId), memberId), "$.data.modules[*].slug"))
                .contains("shift");
        assertThat(slugs(perform(get("/api/v1/templates/" + templateId + "/modules"), memberId), "$.data[*].slug"))
                .contains("shift");
        List<Integer> counts = JsonPath.read(perform(get("/api/v1/templates"), memberId).getResponse()
                .getContentAsString(), "$.data[?(@.id == " + templateId + ")].moduleCount");
        assertThat(counts).containsExactly(3);
        setOpen(false);
        assertClosedView();
    }

    private void assertClosedView() throws Exception {
        assertThat(slugs(perform(get("/api/v1/modules"), memberId), "$.data[*].slug")).doesNotContain("shift");
        assertStatus(perform(get("/api/v1/modules/" + shift), memberId), 403, "FEATURE_GATE_001", "温まった単件");
        assertThat(slugs(perform(get("/api/v1/teams/" + T + "/modules"), memberId), "$.data[*].moduleSlug"))
                .doesNotContain("shift", "file_sharing");
        assertThat(slugs(perform(get("/api/v1/organizations/" + O + "/modules"), orgAdminId), "$.data[*].moduleSlug"))
                .doesNotContain("shift");
        assertThat(slugs(perform(get("/api/v1/templates/" + templateId), memberId), "$.data.modules[*].slug"))
                .doesNotContain("shift");
        assertThat(slugs(perform(get("/api/v1/templates/" + templateId + "/modules"), memberId), "$.data[*].slug"))
                .doesNotContain("shift");
        List<Integer> counts = JsonPath.read(perform(get("/api/v1/templates"), memberId).getResponse()
                .getContentAsString(), "$.data[?(@.id == " + templateId + ")].moduleCount");
        assertThat(counts).containsExactly(2);
    }

    // ───────────────────────── AC-2 切替 ─────────────────────────

    @Nested
    @DisplayName("AC-2 切替（新 PATCH・旧 PUT・テンプレート適用）")
    class Toggles {

        private String teamToggle(Long moduleId) {
            return "/api/v1/teams/" + T + "/modules/" + moduleId + "/toggle";
        }

        private String orgToggle(Long moduleId) {
            return "/api/v1/organizations/" + O + "/modules/" + moduleId + "/toggle";
        }

        private String legacyTeam(Long moduleId) {
            return "/api/v1/teams/" + teamId + "/admin/modules/" + moduleId;
        }

        private String legacyOrg(Long moduleId) {
            return "/api/v1/organizations/" + orgId + "/admin/modules/" + moduleId;
        }

        @Test
        @DisplayName("閉鎖中: 範囲外は有効化・無効化とも 403 FEATURE_GATE_001・DB 不変（team・org の新 PATCH、旧 PUT）")
        void 閉鎖中の範囲外は403() throws Exception {
            setOpen(false);
            Map<Long, String> teamBefore = teamRows(teamId);
            Map<Long, String> orgBefore = orgRows(orgId);

            assertStatus(toggle(teamToggle(shift), adminId, shift, false), 403, "FEATURE_GATE_001", "team 無効化");
            assertStatus(toggle(teamToggle(unknown), adminId, unknown, true), 403, "FEATURE_GATE_001", "team 表に無い有効化");
            assertStatus(toggle(orgToggle(shift), orgAdminId, shift, false), 403, "FEATURE_GATE_001", "org 無効化");
            assertStatus(toggle(orgToggle(unknown), orgAdminId, unknown, true), 403, "FEATURE_GATE_001", "org 有効化");
            assertStatus(legacyPut(legacyTeam(shift), adminId, shift, false), 403, "FEATURE_GATE_001", "旧 team 無効化");
            assertStatus(legacyPut(legacyTeam(unknown), adminId, unknown, true), 403, "FEATURE_GATE_001", "旧 team 有効化");
            assertStatus(legacyPut(legacyOrg(shift), orgAdminId, shift, false), 403, "FEATURE_GATE_001", "旧 org 無効化");

            flushAndClear();
            assertThat(teamRows(teamId)).as("保存済みの状態は変えない").isEqualTo(teamBefore);
            assertThat(orgRows(orgId)).isEqualTo(orgBefore);
        }

        @Test
        @DisplayName("閉鎖中でも範囲内は切り替えられる（新 PATCH・旧 PUT）。X/10 の数え方は非表示の分を含む")
        void 閉鎖中の範囲内は200() throws Exception {
            setOpen(false);
            assertStatus(toggle(teamToggle(gallery), adminId, gallery, false), 200, null, "team 範囲内の無効化");
            assertStatus(legacyPut(legacyTeam(gallery), adminId, gallery, true), 200, null, "旧 team 範囲内の有効化");
            assertStatus(toggle(orgToggle(gallery), orgAdminId, gallery, false), 200, null, "org 範囲内の無効化");
            flushAndClear();
            assertThat(teamRows(teamId).get(gallery)).startsWith("true/");
            assertThat(orgRows(orgId).get(gallery)).startsWith("false/");
            assertThat(teamRows(teamId).get(shift)).as("範囲外の保存値は残る").startsWith("true/");
        }

        @Test
        @DisplayName("ADMIN 限定: DEPUTY_ADMIN は新 PATCH・旧 PUT・テンプレート適用とも 403 COMMON_002（旧経路も DEPUTY を通さない）")
        void DEPUTYは403() throws Exception {
            Map<Long, String> teamBefore = teamRows(teamId);
            assertStatus(toggle(teamToggle(gallery), deputyId, gallery, false), 403, "COMMON_002", "team PATCH");
            assertStatus(legacyPut(legacyTeam(gallery), deputyId, gallery, false), 403, "COMMON_002", "旧 team PUT");
            assertStatus(perform(put("/api/v1/teams/" + T + "/modules/template").param("templateId",
                    String.valueOf(templateId)), deputyId), 403, "COMMON_002", "テンプレート適用");
            assertStatus(toggle(orgToggle(gallery), orgDeputyId, gallery, false), 403, "COMMON_002", "org PATCH");
            assertStatus(legacyPut(legacyOrg(gallery), orgDeputyId, gallery, false), 403, "COMMON_002", "旧 org PUT");
            assertStatus(toggle(teamToggle(gallery), memberId, gallery, false), 403, "COMMON_002", "一般メンバー");
            flushAndClear();
            assertThat(teamRows(teamId)).isEqualTo(teamBefore);
        }

        @Test
        @DisplayName("在籍していない ADMIN（user_roles だけ）は 403 COMMON_002（新 PATCH・旧 PUT・テンプレート適用・org）")
        void 在籍していないADMINは403() throws Exception {
            Map<Long, String> teamBefore = teamRows(teamId);
            Map<Long, String> orgBefore = orgRows(orgId);
            assertStatus(toggle(teamToggle(gallery), roleOnlyAdminId, gallery, false), 403, "COMMON_002", "team PATCH");
            assertStatus(legacyPut(legacyTeam(gallery), roleOnlyAdminId, gallery, false), 403, "COMMON_002", "旧 team PUT");
            assertStatus(perform(put("/api/v1/teams/" + T + "/modules/template").param("templateId",
                    String.valueOf(templateId)), roleOnlyAdminId), 403, "COMMON_002", "テンプレート適用");
            assertStatus(toggle(orgToggle(gallery), orgRoleOnlyAdminId, gallery, false), 403, "COMMON_002", "org PATCH");
            assertStatus(legacyPut(legacyOrg(gallery), orgRoleOnlyAdminId, gallery, false), 403, "COMMON_002", "旧 org PUT");
            flushAndClear();
            assertThat(teamRows(teamId)).isEqualTo(teamBefore);
            assertThat(orgRows(orgId)).isEqualTo(orgBefore);
        }

        @Test
        @DisplayName("他テナントの ADMIN・非所属は、閉鎖中の範囲外でも閉鎖より先に既存の 403 COMMON_002")
        void 他テナントは閉鎖より先に403() throws Exception {
            setOpen(false);
            Map<Long, String> teamBefore = teamRows(teamId);
            assertStatus(toggle(teamToggle(shift), otherAdminId, shift, true), 403, "COMMON_002", "他チーム ADMIN");
            assertStatus(legacyPut(legacyTeam(shift), otherAdminId, shift, true), 403, "COMMON_002", "他チーム ADMIN 旧");
            assertStatus(toggle(orgToggle(shift), adminId, shift, true), 403, "COMMON_002", "非所属（チーム ADMIN が組織へ）");
            assertStatus(toggle(teamToggle(shift), deputyId, shift, true), 403, "COMMON_002", "DEPUTY は閉鎖より先");
            flushAndClear();
            assertThat(teamRows(teamId)).isEqualTo(teamBefore);
        }

        @Test
        @DisplayName("パスと本文の moduleId が違えば 400 COMMON_001（閉鎖より先）・DB 不変")
        void ID不一致は400() throws Exception {
            setOpen(false);
            Map<Long, String> teamBefore = teamRows(teamId);
            Map<Long, String> orgBefore = orgRows(orgId);
            assertStatus(toggle(teamToggle(gallery), adminId, shift, false), 400, "COMMON_001", "team PATCH");
            assertStatus(toggle(orgToggle(gallery), orgAdminId, shift, false), 400, "COMMON_001", "org PATCH");
            assertStatus(legacyPut(legacyTeam(gallery), adminId, shift, false), 400, "COMMON_001", "旧 team PUT");
            assertStatus(legacyPut(legacyOrg(gallery), orgAdminId, shift, false), 400, "COMMON_001", "旧 org PUT");
            assertStatus(perform(put("/api/v1/teams/" + teamId + "/admin/modules/not-a-number")
                            .contentType(MediaType.APPLICATION_JSON).content(toggleJson(gallery, false)), adminId),
                    400, "COMMON_001", "旧 team PUT の数値でない ID");
            flushAndClear();
            assertThat(teamRows(teamId)).isEqualTo(teamBefore);
            assertThat(orgRows(orgId)).isEqualTo(orgBefore);
        }

        @Test
        @DisplayName("旧 PUT は ADMIN 判定より先にスコープの実在を見る: 存在しない ID は 404（TEAM_001・ORG_001）。権限の無い利用者でも 403 より先")
        void 旧PUTの不在スコープは404() throws Exception {
            long missing = 926_171_999_999L;
            assertStatus(legacyPut("/api/v1/teams/" + missing + "/admin/modules/" + gallery, adminId, gallery, true),
                    404, "TEAM_001", "旧 team PUT・不在");
            assertStatus(legacyPut("/api/v1/teams/" + missing + "/admin/modules/" + gallery, memberId, gallery, true),
                    404, "TEAM_001", "旧 team PUT・不在・MEMBER");
            assertStatus(legacyPut("/api/v1/organizations/" + missing + "/admin/modules/" + gallery, orgAdminId, gallery, true),
                    404, "ORG_001", "旧 org PUT・不在");
            assertStatus(legacyPut("/api/v1/organizations/" + missing + "/admin/modules/" + gallery, memberId, gallery, true),
                    404, "ORG_001", "旧 org PUT・不在・非所属");
        }

        @Test
        @DisplayName("旧 PUT は、ロールと在籍が残った論理削除済みのチーム・組織にも 404 を返し、DB を変えない")
        void 旧PUTの論理削除スコープは404でDB不変() throws Exception {
            Map<Long, String> teamBefore = teamRows(teamId);
            Map<Long, String> orgBefore = orgRows(orgId);
            em.createNativeQuery("UPDATE teams SET deleted_at = CURRENT_TIMESTAMP WHERE id = :t")
                    .setParameter("t", teamId).executeUpdate();
            em.createNativeQuery("UPDATE organizations SET deleted_at = CURRENT_TIMESTAMP WHERE id = :o")
                    .setParameter("o", orgId).executeUpdate();
            flushAndClear();
            assertStatus(legacyPut(legacyTeam(gallery), adminId, gallery, false), 404, "TEAM_001", "旧 team PUT・論理削除");
            assertStatus(legacyPut(legacyTeam(shift), adminId, shift, false), 404, "TEAM_001", "旧 team PUT・論理削除・範囲外");
            assertStatus(legacyPut(legacyOrg(gallery), orgAdminId, gallery, false), 404, "ORG_001", "旧 org PUT・論理削除");
            flushAndClear();
            assertThat(teamRows(teamId)).as("チームの有効化行は変わらない").isEqualTo(teamBefore);
            assertThat(orgRows(orgId)).as("組織の有効化行は変わらない").isEqualTo(orgBefore);
        }

        @Test
        @DisplayName("旧 org PUT は従来どおり DB を書かない（ADMIN・在籍・範囲内なら 200）")
        void 旧orgPUTはDBを書かない() throws Exception {
            Map<Long, String> orgBefore = orgRows(orgId);
            assertStatus(legacyPut(legacyOrg(gallery), orgAdminId, gallery, false), 200, null, "旧 org PUT");
            flushAndClear();
            assertThat(orgRows(orgId)).isEqualTo(orgBefore);
        }

        @Test
        @DisplayName("AC-5: 閉鎖中も上限は非表示の分を含めて数える（範囲外 1＋範囲内 9 で 10 件なら、範囲内の追加は TMPL_003）")
        void 上限は非表示の分を含む() throws Exception {
            for (int i = 0; i < 8; i++) {
                Long m = optionalModule("social", 63);
                enableForTeam(teamId, m);
            }
            Long extra = optionalModule("voting", 36);
            flushAndClear();
            setOpen(false);
            MvcResult catalog = perform(get("/api/v1/teams/" + T + "/modules/catalog"), memberId);
            assertThat((Integer) JsonPath.read(catalog.getResponse().getContentAsString(), "$.data.enabledCount"))
                    .isEqualTo(10);
            assertStatus(toggle(teamToggle(extra), adminId, extra, true), 400, "TMPL_003", "上限 10");
        }
    }
}
