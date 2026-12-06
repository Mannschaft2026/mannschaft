package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import java.lang.reflect.Method;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * {@link ScopeSlugIdConverter} を MVC を介さず直接呼ぶ単体テスト（試練 / red 先行。CMP-261126-1100 AC1・AC2・AC7）。
 *
 * <p>判定材料はマッチしたパターン（{@link HandlerMapping#BEST_MATCHING_PATTERN_ATTRIBUTE}）と対象引数の
 * {@code @PathVariable} だけであることを、リクエスト属性を直接組み立てて確かめる。
 * リクエストコンテキストが無い（MVC 外）・パターン属性が無い場合は非数値を拒否する（旧実装は TEAM 解決）。</p>
 *
 * <p>拒否時の例外型は実装役に委ねる（MVC では 400 COMMON_001 に写像されること自体は
 * {@link ScopeSlugIdConverterAllowlistContractTest} で固定する）。ここでは「例外になる」「404 意図の
 * 例外ではない」「Service を呼ばない」だけを要求する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeSlugIdConverter パターン規則の単体テスト（CMP-261126-1100）")
class ScopeSlugIdConverterPatternRuleTest {

    private static final String SLUG = "dup-slug";

    @Mock
    private TeamService teamService;

    @Mock
    private OrganizationService organizationService;

    private ScopeSlugIdConverter converter;

    @BeforeEach
    void setUp() {
        converter = new ScopeSlugIdConverter(teamService, organizationService);
        lenient().when(teamService.resolveTeamId(anyString())).thenReturn(77L);
        lenient().when(organizationService.resolveOrgId(anyString())).thenReturn(4242L);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void リクエストコンテキストなし_PathVariableのteamIdでも非数値は拒否しServiceを呼ばない() throws Exception {
        RequestContextHolder.resetRequestAttributes();

        assertRejected(SLUG, descriptor("team", Long.class));
    }

    @Test
    void リクエストコンテキストなし_数値はそのまま() throws Exception {
        RequestContextHolder.resetRequestAttributes();

        assertThat(converter.convert("123", TypeDescriptor.valueOf(String.class), descriptor("team", Long.class)))
                .isEqualTo(123L);
        verifyNoResolution();
    }

    @Test
    void パターン属性なし_URIがteams配下でも非数値は拒否する() throws Exception {
        // パターンが無い＝ハンドラ解決前（フィルタ等）や MVC 外の変換。URI の値一致では解決しない
        bindRequest("/api/v1/teams/" + SLUG + "/probe", null, Map.of());

        assertRejected(SLUG, descriptor("team", Long.class));
    }

    @Test
    void パターンの直前リテラルteams_PathVariable_チームとして解決() throws Exception {
        bindRequest("/api/v1/teams/" + SLUG + "/probe", "/api/v1/teams/{teamId}/probe", Map.of("teamId", SLUG));

        assertThat(converter.convert(SLUG, TypeDescriptor.valueOf(String.class), descriptor("team", Long.class)))
                .isEqualTo(77L);
        verify(organizationService, never()).resolveOrgId(anyString());
    }

    @Test
    void パターンの直前リテラルorganizations_PathVariable_組織として解決() throws Exception {
        bindRequest("/api/v1/organizations/" + SLUG + "/probe", "/api/v1/organizations/{organizationId}/probe",
                Map.of("organizationId", SLUG));

        assertThat(converter.convert(SLUG, TypeDescriptor.valueOf(String.class), descriptor("org", Long.class)))
                .isEqualTo(4242L);
        verify(teamService, never()).resolveTeamId(anyString());
    }

    @Test
    void 正規表現つき変数_teamId_regex_でも直前リテラルteamsならチームとして解決() throws Exception {
        bindRequest("/api/v1/teams/" + SLUG + "/probe", "/api/v1/teams/{teamId:[a-z0-9-]+}/probe",
                Map.of("teamId", SLUG));

        assertThat(converter.convert(SLUG, TypeDescriptor.valueOf(String.class), descriptor("team", Long.class)))
                .isEqualTo(77L);
    }

    @Test
    void 種類が変数のパターン_URIの実値がteamsでも非数値は拒否() throws Exception {
        bindRequest("/api/v1/teams/" + SLUG + "/repair-plan", "/api/v1/{scopeType}/{scopeId}/repair-plan",
                Map.of("scopeType", "teams", "scopeId", SLUG));

        assertRejected(SLUG, descriptor("scope", Long.class));
    }

    @Test
    void クエリのorganizationId_URIにorganizationsがあっても非数値は拒否() throws Exception {
        // /organizations/{x}/... 配下のクエリ organizationId でも、@RequestParam は許可外
        bindRequest("/api/v1/organizations/5/ads", "/api/v1/organizations/{organizationId}/ads",
                Map.of("organizationId", "5"));

        assertRejected(SLUG, descriptor("queryOrg", Long.class));
    }

    @Test
    void パス変数名がパターンに無い引数は拒否() throws Exception {
        // 引数名 teamId のクエリを、たまたま同名のパス変数があるパターンで受けた場合でも @PathVariable でなければ拒否
        bindRequest("/api/v1/teams/1/x", "/api/v1/teams/{teamId}/x", Map.of("teamId", "1"));

        assertRejected(SLUG, descriptor("queryTeam", Long.class));
    }

    // ───────────────────────── helpers ─────────────────────────

    private void assertRejected(String value, TypeDescriptor target) {
        assertThatThrownBy(() -> converter.convert(value, TypeDescriptor.valueOf(String.class), target))
                .as("許可外の非数値は例外（400 に写像される）。チーム/組織 ID を返してはならない")
                .satisfies(ex -> assertThat(ex.getMessage() == null ? "" : ex.getMessage())
                        .as("404（不在 slug）の意図で失敗させてはならない")
                        .doesNotContain("見つかりません"));
        verifyNoResolution();
    }

    private void verifyNoResolution() {
        verify(teamService, never()).resolveTeamId(anyString());
        verify(organizationService, never()).resolveOrgId(anyString());
    }

    private static void bindRequest(String uri, String pattern, Map<String, String> uriVariables) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        if (pattern != null) {
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, uriVariables);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static TypeDescriptor descriptor(String methodName, Class<?> type) throws Exception {
        Method method = Probe.class.getDeclaredMethod(methodName, type);
        MethodParameter parameter = new MethodParameter(method, 0);
        parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
        return new TypeDescriptor(parameter);
    }

    /** 引数の注釈と名前だけを提供するプローブ（呼び出さない）。 */
    @SuppressWarnings("unused")
    static class Probe {
        void team(@PathVariable Long teamId) {
        }

        void org(@PathVariable Long organizationId) {
        }

        void scope(@PathVariable Long scopeId) {
        }

        void queryOrg(@RequestParam Long organizationId) {
        }

        void queryTeam(@RequestParam Long teamId) {
        }
    }
}
