package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.format.support.FormattingConversionService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@link ScopeSlugIdConverter} の slug 解決許可リスト契約表（試練 / red 先行。CMP-261126-1100 AC1〜AC4・AC7）。
 *
 * <h3>規則（陣立て書 p1-scope-slug-1100 / マスター決定 2026-12-02）</h3>
 * <p>slug 解決を許すのは、<b>マッチしたパターン</b>（{@code HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE}）上で
 * 直前のセグメントが<b>リテラル</b>の {@code teams} / {@code organizations} である {@code @PathVariable} だけ。
 * それ以外（クエリ・ヘッダ・注釈なし・{@code @ModelAttribute}/record フィールド・scope でないパス変数・
 * 種類が変数のパス {@code /scopes/{scopeType}/{scopeId}}・{@code /{scope}/{scopeId}}）は<b>数値のみ</b>で、
 * 非数値は 400 COMMON_001。TeamService / OrganizationService を呼ばない。解決先は URI の値一致ではなく
 * パターン上の直前リテラルで決める（{@code detectScope} の値一致判定は廃止）。</p>
 *
 * <h3>red の理由（実装前）</h3>
 * <p>現行コンバータは引数名 {@code organizationId} なら場所を問わず組織として解決し、それ以外は URI の
 * 値一致で直前セグメントを探し、見つからなければ TEAM として解決する。そのため許可外の非数値が 200
 * （チーム／組織 ID）になる・Service が呼ばれる・同値 slug で取り違える。また
 * {@code GlobalExceptionHandler#isUnresolvedScopeSlug} は引数名だけで 404 に写像するため、クエリの非数値が 404 になる。</p>
 *
 * <p>Service の stub は「呼ばれたら 200 で越境 ID が返る」状況を作るため lenient にしている
 * （実装後に呼ばれなくなっても不要 stub で落ちないように）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeSlugIdConverter 許可リスト契約表（CMP-261126-1100）")
class ScopeSlugIdConverterAllowlistContractTest {

    private static final long ORG_ID = 4242L;
    private static final long TEAM_ID = 77L;
    private static final String SLUG = "dup-slug";

    @Mock
    private TeamService teamService;

    @Mock
    private OrganizationService organizationService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ScopeSlugIdConverter converter = new ScopeSlugIdConverter(teamService, organizationService);
        FormattingConversionService conversionService = new DefaultFormattingConversionService();
        conversionService.addConverter(converter);
        mockMvc = MockMvcBuilders.standaloneSetup(new AllowlistProbeController())
                .setConversionService(conversionService)
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .build();
        // 呼ばれたら越境 ID が返る状況（実装後は呼ばれない）
        lenient().when(teamService.resolveTeamId(anyString())).thenReturn(TEAM_ID);
        lenient().when(organizationService.resolveOrgId(anyString())).thenReturn(ORG_ID);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2: 許可パターン（直前リテラル teams / organizations の @PathVariable）は解決が不変
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC2: 許可パターンの slug 解決")
    class Allowed {

        @Test
        void チームのパス変数_直前リテラルteams_チームとして解決される() throws Exception {
            mockMvc.perform(get("/api/v1/teams/" + SLUG + "/probe"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(String.valueOf(TEAM_ID)));
            verify(organizationService, never()).resolveOrgId(anyString());
        }

        @Test
        void 組織のパス変数_直前リテラルorganizations_組織として解決される() throws Exception {
            mockMvc.perform(get("/api/v1/organizations/" + SLUG + "/probe"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(String.valueOf(ORG_ID)));
            verify(teamService, never()).resolveTeamId(anyString());
        }

        @Test
        void 変数名がidでも直前リテラルteamsならチームとして解決される() throws Exception {
            mockMvc.perform(get("/api/v1/teams/" + SLUG + "/by-id"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(String.valueOf(TEAM_ID)));
            verify(organizationService, never()).resolveOrgId(anyString());
        }

        @Test
        void 明示名つきPathVariableでも直前リテラルorganizationsなら組織として解決される() throws Exception {
            mockMvc.perform(get("/api/v1/organizations/" + SLUG + "/explicit"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(String.valueOf(ORG_ID)));
            verify(teamService, never()).resolveTeamId(anyString());
        }

        @Test
        void ネスト_同値slugがURIに2つあっても_直前リテラルで組織とチームを取り違えない() throws Exception {
            // 旧 detectScope は URI 上で最初に値一致した位置（organizations の直後）を見て teamId も組織扱いした
            mockMvc.perform(get("/api/v1/organizations/" + SLUG + "/teams/" + SLUG + "/nested"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(ORG_ID + ":" + TEAM_ID));
        }

        @Test
        void ネスト_同値slugの逆順_teams配下のorganizationsでも取り違えない() throws Exception {
            mockMvc.perform(get("/api/v1/teams/" + SLUG + "/organizations/" + SLUG + "/reverse"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(TEAM_ID + ":" + ORG_ID));
        }

        @Test
        void 不在の組織slug_404_COMMON_005() throws Exception {
            lenient().when(organizationService.resolveOrgId("ghost-org"))
                    .thenThrow(new BusinessException(OrgErrorCode.ORG_001));
            mockMvc.perform(get("/api/v1/organizations/ghost-org/probe"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("COMMON_005"));
        }

        @Test
        void 不在のチームslug_404_COMMON_005() throws Exception {
            lenient().when(teamService.resolveTeamId("ghost-team"))
                    .thenThrow(new IllegalStateException("team not found"));
            mockMvc.perform(get("/api/v1/teams/ghost-team/probe"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("COMMON_005"));
        }

        @Test
        void 不在のチームslug_変数名がidでも許可パターンなら404_COMMON_005() throws Exception {
            // isUnresolvedScopeSlug は引数名（organizationId/orgId/teamId）で判定していたため、
            // 許可パターンでも変数名が id だと 400 に落ちていた。判定は許可リストと同じ規則に揃える。
            lenient().when(teamService.resolveTeamId("ghost-team"))
                    .thenThrow(new IllegalStateException("team not found"));
            mockMvc.perform(get("/api/v1/teams/ghost-team/by-id"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("COMMON_005"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1・AC3・AC4・AC7: 許可外は数値のみ（非数値は 400 COMMON_001・Service を呼ばない）
    // ═════════════════════════════════════════════════════════════════════

    /** 許可外の入口と、そこへ非数値を渡す要求の表。 */
    static Stream<Arguments> rejectedCases() {
        return Stream.of(
                Arguments.of("クエリ scopeId", get("/api/v1/q/scope-id").param("scopeId", SLUG)),
                Arguments.of("クエリ organizationId（#4921 は組織解決していた）",
                        get("/api/v1/q/organization-id").param("organizationId", SLUG)),
                Arguments.of("クエリ organizationId 明示名（Java 引数名は別）",
                        get("/api/v1/q/organization-id-explicit").param("organizationId", SLUG)),
                Arguments.of("クエリ organization_id（RepairPlanItemCsv と同形）",
                        get("/api/v1/q/organization-id-snake").param("organization_id", SLUG)),
                Arguments.of("クエリ teamId", get("/api/v1/q/team-id").param("teamId", SLUG)),
                Arguments.of("クエリ scope_id（Activity と同形）",
                        get("/api/v1/q/scope-id-snake").param("scope_type", "ORGANIZATION").param("scope_id", SLUG)),
                Arguments.of("ヘッダ X-Organization-Id（RepairPlanScenario と同形）",
                        get("/api/v1/h/organization").header("X-Organization-Id", SLUG)),
                Arguments.of("注釈なし単純型 Long teamId", get("/api/v1/plain/team").param("teamId", SLUG)),
                Arguments.of("@ModelAttribute record フィールド organizationId",
                        get("/api/v1/model/record").param("organizationId", SLUG)),
                Arguments.of("@ModelAttribute JavaBean フィールド teamId（RecruitmentListingSearchRequest と同形）",
                        get("/api/v1/model/bean").param("teamId", SLUG)),
                Arguments.of("scope でないパス変数 userId（直前リテラル members）",
                        get("/api/v1/teams/123/members/" + SLUG)),
                Arguments.of("scope でないパス変数 id（直前リテラル activities）", get("/api/v1/activities/" + SLUG)),
                Arguments.of("種類が変数 /scopes/{scopeType}/{scopeId}（RecruitmentPenalty と同形）",
                        get("/api/v1/scopes/ORGANIZATION/" + SLUG + "/penalty-settings")),
                Arguments.of("種類が変数 /scopes/{scopeType}/{teamId}（変数名が teamId でも数値のみ）",
                        get("/api/v1/scopes/TEAM/" + SLUG + "/named-team-id")),
                Arguments.of("種類が変数 /{scopeType}/{scopeId}（URI の実値が teams でもパターンは変数）",
                        get("/api/v1/teams/" + SLUG + "/repair-plan")),
                Arguments.of("種類が変数 /{scopeType}/{scopeId}（URI の実値が organizations でもパターンは変数）",
                        get("/api/v1/organizations/" + SLUG + "/repair-plan")),
                Arguments.of("種類が変数 /{scope}/{scopeId}（Vendor と同形）",
                        get("/api/v1/organization/" + SLUG + "/vendors")),
                Arguments.of("種類が変数 /system-admin/{scopeType}/{scopeId}/force-unarchive と同形",
                        get("/api/v1/system-admin/ORGANIZATION/" + SLUG + "/force-unarchive")),
                Arguments.of("種類が変数 /me/calendar-layers/{scopeType}/{scopeId} と同形",
                        get("/api/v1/me/calendar-layers/TEAM/" + SLUG)));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedCases")
    @DisplayName("許可外の Long へ非数値 → 400 COMMON_001・Team/OrganizationService を呼ばない")
    void 許可外のLongに非数値_400_COMMON_001でServiceを呼ばない(String label, MockHttpServletRequestBuilder request)
            throws Exception {
        mockMvc.perform(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));

        verify(teamService, never()).resolveTeamId(anyString());
        verify(organizationService, never()).resolveOrgId(anyString());
    }

    /** 同じ入口へ数値を渡す要求の表（数値はどこでも素通し）。 */
    static Stream<Arguments> numericCases() {
        return Stream.of(
                Arguments.of("クエリ scopeId", get("/api/v1/q/scope-id").param("scopeId", "901"), "901"),
                Arguments.of("クエリ organizationId", get("/api/v1/q/organization-id").param("organizationId", "902"), "902"),
                Arguments.of("クエリ organization_id",
                        get("/api/v1/q/organization-id-snake").param("organization_id", "903"), "903"),
                Arguments.of("ヘッダ X-Organization-Id", get("/api/v1/h/organization").header("X-Organization-Id", "904"), "904"),
                Arguments.of("注釈なし単純型", get("/api/v1/plain/team").param("teamId", "905"), "905"),
                Arguments.of("@ModelAttribute record", get("/api/v1/model/record").param("organizationId", "906"), "906"),
                Arguments.of("@ModelAttribute JavaBean", get("/api/v1/model/bean").param("teamId", "907"), "907"),
                Arguments.of("パス変数 userId", get("/api/v1/teams/123/members/908"), "908"),
                Arguments.of("/scopes/{scopeType}/{scopeId}", get("/api/v1/scopes/ORGANIZATION/909/penalty-settings"), "909"),
                Arguments.of("/{scopeType}/{scopeId}", get("/api/v1/teams/910/repair-plan"), "910"),
                Arguments.of("/teams/{teamId}", get("/api/v1/teams/911/probe"), "911"),
                Arguments.of("/organizations/{organizationId}", get("/api/v1/organizations/912/probe"), "912"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("numericCases")
    @DisplayName("数値はどこでも素通し（Service を呼ばない）")
    void 数値IDはどこでもそのままLong(String label, MockHttpServletRequestBuilder request, String expected)
            throws Exception {
        mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(content().string(expected));

        verify(teamService, never()).resolveTeamId(anyString());
        verify(organizationService, never()).resolveOrgId(anyString());
    }

    @Test
    @DisplayName("AC4: クエリ organizationId の非数値は 404 ではなく 400（isUnresolvedScopeSlug は @PathVariable 限定）")
    void クエリorganizationIdの非数値は404でなく400() throws Exception {
        lenient().when(organizationService.resolveOrgId("ghost-org"))
                .thenThrow(new BusinessException(OrgErrorCode.ORG_001));

        mockMvc.perform(get("/api/v1/q/organization-id").param("organizationId", "ghost-org"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("AC4: クエリ teamId の非数値は 404 ではなく 400")
    void クエリteamIdの非数値は404でなく400() throws Exception {
        lenient().when(teamService.resolveTeamId("ghost-team"))
                .thenThrow(new IllegalStateException("team not found"));

        mockMvc.perform(get("/api/v1/q/team-id").param("teamId", "ghost-team"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
        verify(teamService, never()).resolveTeamId(anyString());
    }

    @Test
    @DisplayName("AC1: 許可外の非数値で 400 になったとき、レスポンスに越境した ID が現れない")
    void 許可外の非数値でチームIDも組織IDも返らない() throws Exception {
        String body = mockMvc.perform(get("/api/v1/q/scope-id").param("scopeId", SLUG))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(String.valueOf(TEAM_ID)).doesNotContain(String.valueOf(ORG_ID));
    }

    // ═════════════════════════════════════════════════════════════════════
    // テスト専用コントローラ（実コントローラと同形の受け方を並べる）
    // ═════════════════════════════════════════════════════════════════════

    /** {@code RecruitmentListingSearchRequest} 型の record 版。 */
    record RecordSearch(Long organizationId, String keyword) {
    }

    /** JavaBean 版（setter バインド）。 */
    static class BeanSearch {
        private Long teamId;

        public Long getTeamId() {
            return teamId;
        }

        public void setTeamId(Long teamId) {
            this.teamId = teamId;
        }
    }

    @RestController
    static class AllowlistProbeController {

        // ---- 許可パターン ----

        @GetMapping("/api/v1/teams/{teamId}/probe")
        String team(@PathVariable Long teamId) {
            return String.valueOf(teamId);
        }

        @GetMapping("/api/v1/organizations/{organizationId}/probe")
        String org(@PathVariable Long organizationId) {
            return String.valueOf(organizationId);
        }

        @GetMapping("/api/v1/teams/{id}/by-id")
        String teamById(@PathVariable Long id) {
            return String.valueOf(id);
        }

        @GetMapping("/api/v1/organizations/{orgPathId}/explicit")
        String orgExplicit(@PathVariable("orgPathId") Long organization) {
            return String.valueOf(organization);
        }

        @GetMapping("/api/v1/organizations/{orgId}/teams/{teamId}/nested")
        String nested(@PathVariable Long orgId, @PathVariable Long teamId) {
            return orgId + ":" + teamId;
        }

        @GetMapping("/api/v1/teams/{teamId}/organizations/{orgId}/reverse")
        String reverse(@PathVariable Long teamId, @PathVariable Long orgId) {
            return teamId + ":" + orgId;
        }

        // ---- 許可外: クエリ・ヘッダ・注釈なし・モデル ----

        @GetMapping("/api/v1/q/scope-id")
        String scopeId(@RequestParam Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/q/organization-id")
        String organizationId(@RequestParam Long organizationId) {
            return String.valueOf(organizationId);
        }

        @GetMapping("/api/v1/q/organization-id-explicit")
        String organizationIdExplicit(@RequestParam(value = "organizationId") Long org) {
            return String.valueOf(org);
        }

        @GetMapping("/api/v1/q/organization-id-snake")
        String organizationIdSnake(@RequestParam(value = "organization_id", required = false) Long organizationIdParam) {
            return String.valueOf(organizationIdParam);
        }

        @GetMapping("/api/v1/q/team-id")
        String teamIdQuery(@RequestParam Long teamId) {
            return String.valueOf(teamId);
        }

        @GetMapping("/api/v1/q/scope-id-snake")
        String scopeIdSnake(@RequestParam("scope_type") String scopeType, @RequestParam("scope_id") Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/h/organization")
        String header(@RequestHeader("X-Organization-Id") Long organizationId) {
            return String.valueOf(organizationId);
        }

        @GetMapping("/api/v1/plain/team")
        String plain(Long teamId) {
            return String.valueOf(teamId);
        }

        @GetMapping("/api/v1/model/record")
        String modelRecord(@ModelAttribute RecordSearch search) {
            return String.valueOf(search.organizationId());
        }

        @GetMapping("/api/v1/model/bean")
        String modelBean(@ModelAttribute BeanSearch search) {
            return String.valueOf(search.getTeamId());
        }

        // ---- 許可外: scope でないパス変数 ----

        @GetMapping("/api/v1/teams/{teamId}/members/{userId}")
        String member(@PathVariable Long teamId, @PathVariable Long userId) {
            return String.valueOf(userId);
        }

        @GetMapping("/api/v1/activities/{id}")
        String activity(@PathVariable Long id) {
            return String.valueOf(id);
        }

        // ---- 許可外: 種類が変数のパス ----

        @GetMapping("/api/v1/scopes/{scopeType}/{scopeId}/penalty-settings")
        String penalty(@PathVariable String scopeType, @PathVariable Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/scopes/{scopeType}/{teamId}/named-team-id")
        String namedTeamId(@PathVariable String scopeType, @PathVariable Long teamId) {
            return String.valueOf(teamId);
        }

        @GetMapping("/api/v1/{scopeType}/{scopeId}/repair-plan")
        String repairPlan(@PathVariable String scopeType, @PathVariable Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/{scope}/{scopeId}/vendors")
        String vendors(@PathVariable String scope, @PathVariable Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/system-admin/{scopeType}/{scopeId}/force-unarchive")
        String forceUnarchive(@PathVariable String scopeType, @PathVariable Long scopeId) {
            return String.valueOf(scopeId);
        }

        @GetMapping("/api/v1/me/calendar-layers/{scopeType}/{scopeId}")
        String calendarLayer(@PathVariable String scopeType, @PathVariable Long scopeId) {
            return String.valueOf(scopeId);
        }
    }
}
