package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import java.lang.reflect.Method;
import java.net.URL;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 番人（AC7・CMP-261126-1100）: 実在する全コントローラの {@code Long} 引数を表にし、slug 解決の許可リストを固定する。
 *
 * <p>本番 {@code com.mannschaft.app} 配下の {@code @Controller}（{@code @RestController} を含む）を走査し、
 * 各ハンドラの各マッピングパターンと各 {@code Long}/{@code long} 引数の組ごとに、本番と同じ形のリクエスト属性
 * （{@link HandlerMapping#BEST_MATCHING_PATTERN_ATTRIBUTE}・{@link HandlerMapping#URI_TEMPLATE_VARIABLES_ATTRIBUTE}）を
 * 組み立てて {@link ScopeSlugIdConverter} に非数値を渡す。期待値はテスト側の独立した判定（オラクル）で決める:</p>
 * <ul>
 *   <li>許可: {@code @PathVariable} で、その変数がパターン上にあり、直前セグメントがリテラル {@code teams}
 *       （→ TeamService）または {@code organizations}（→ OrganizationService）。</li>
 *   <li>それ以外はすべて拒否（例外・Service 呼び出しなし）。</li>
 * </ul>
 * <p>新しいコントローラが加わっても同じ規則で自動的に表へ載るため、許可外の slug 解決が再び入り込むのを防ぐ。</p>
 *
 * <p>red の理由（実装前）: 現行は引数名 {@code organizationId} を場所を問わず組織解決し、それ以外は URI の値一致
 * （見つからなければ TEAM）で解決するため、許可外の大半の {@code Long} が Service を呼んで ID を返す。</p>
 */
@DisplayName("番人: 全コントローラの Long 引数の slug 解決許可リスト（CMP-261126-1100 AC7）")
class ScopeSlugAllowlistControllerScanGuardTest {

    private static final String BASE_PACKAGE = "com.mannschaft.app";
    private static final String SLUG = "zz-scan-probe-slug";
    private static final long TEAM_ID = 11L;
    private static final long ORG_ID = 22L;
    private static final AntPathMatcher PATHS = new AntPathMatcher();

    private enum Expected { TEAM, ORGANIZATION, REJECT }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void 全コントローラのLong引数は許可パターンだけslug解決し_それ以外は非数値を拒否する() throws Exception {
        TeamService teamService = mock(TeamService.class);
        OrganizationService organizationService = mock(OrganizationService.class);
        when(teamService.resolveTeamId(anyString())).thenReturn(TEAM_ID);
        when(organizationService.resolveOrgId(anyString())).thenReturn(ORG_ID);
        ScopeSlugIdConverter converter = new ScopeSlugIdConverter(teamService, organizationService);

        List<String> violations = new ArrayList<>();
        int allowedTeam = 0;
        int allowedOrg = 0;
        int rejected = 0;

        for (Class<?> controller : productionControllers()) {
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping methodMapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (methodMapping == null || method.isSynthetic() || method.isBridge()) {
                    continue;
                }
                for (String pattern : patterns(controller, methodMapping)) {
                    for (int i = 0; i < method.getParameterCount(); i++) {
                        Class<?> type = method.getParameterTypes()[i];
                        if (type != Long.class && type != long.class) {
                            continue;
                        }
                        MethodParameter parameter = new MethodParameter(method, i);
                        parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
                        Expected expected = oracle(parameter, pattern);
                        switch (expected) {
                            case TEAM -> allowedTeam++;
                            case ORGANIZATION -> allowedOrg++;
                            case REJECT -> rejected++;
                        }

                        bindRequest(pattern);
                        clearInvocations(teamService, organizationService);
                        Object result;
                        Throwable failure = null;
                        try {
                            result = converter.convert(SLUG, TypeDescriptor.valueOf(String.class),
                                    new TypeDescriptor(parameter));
                        } catch (RuntimeException e) {
                            result = null;
                            failure = e;
                        }
                        int teamCalls = mockingDetails(teamService).getInvocations().size();
                        int orgCalls = mockingDetails(organizationService).getInvocations().size();
                        String where = controller.getSimpleName() + "#" + method.getName() + "(" + parameter.getParameterName()
                                + ") " + pattern;
                        String outcome = check(expected, result, failure, teamCalls, orgCalls);
                        if (outcome != null) {
                            violations.add(where + " → 期待 " + expected + " / " + outcome);
                        }
                    }
                }
            }
        }

        // 走査が空振りしていないこと（実在の org/team 系コントローラが表に載っている）
        assertThat(allowedTeam).as("直前リテラル teams の @PathVariable Long が表に載る").isGreaterThan(50);
        assertThat(allowedOrg).as("直前リテラル organizations の @PathVariable Long が表に載る").isGreaterThan(50);
        assertThat(rejected).as("許可外の Long が表に載る").isGreaterThan(100);

        // 許可側（TEAM/ORGANIZATION 期待）の違反＝既存の slug 解決の回帰を先頭に並べる
        violations.sort(java.util.Comparator.comparing(v -> v.contains("期待 REJECT")));
        assertThat(violations.size())
                .as("許可リスト違反 %d 件（許可 team=%d / org=%d、拒否 %d）。先頭 40 件:%n%s", violations.size(),
                        allowedTeam, allowedOrg, rejected,
                        String.join(System.lineSeparator(), violations.subList(0, Math.min(40, violations.size()))))
                .isZero();
    }

    @Test
    void OrgScopeId_TeamScopeId型の引数は_PathVariableでのみ受ける() throws Exception {
        // OrgScopeId / TeamScopeId は専用コンバータが常に slug を解決する型。@PathVariable 以外
        // （@RequestParam・ヘッダ・@ModelAttribute・注釈なし）で受けると、許可リスト外の位置で slug 解決が入り込む。
        List<String> violations = new ArrayList<>();
        int pathVariables = 0;
        for (Class<?> controller : productionControllers()) {
            for (Method method : controller.getDeclaredMethods()) {
                // ハンドラ（@RequestMapping 系）だけが対象。private ヘルパー（値の取り出し等）は HTTP の入口ではない
                if (method.isSynthetic() || method.isBridge()
                        || AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class) == null) {
                    continue;
                }
                for (int i = 0; i < method.getParameterCount(); i++) {
                    Class<?> type = method.getParameterTypes()[i];
                    if (type != OrgScopeId.class && type != TeamScopeId.class) {
                        continue;
                    }
                    MethodParameter parameter = new MethodParameter(method, i);
                    if (parameter.hasParameterAnnotation(PathVariable.class)) {
                        pathVariables++;
                    } else {
                        violations.add(controller.getSimpleName() + "#" + method.getName() + "(引数 " + i + ": "
                                + type.getSimpleName() + ") は @PathVariable ではない");
                    }
                }
            }
        }
        assertThat(pathVariables).as("@PathVariable の OrgScopeId/TeamScopeId が表に載る").isGreaterThan(0);
        assertThat(violations).as("OrgScopeId/TeamScopeId は @PathVariable 専用").isEmpty();
    }

    private static String check(Expected expected, Object result, Throwable failure, int teamCalls, int orgCalls) {
        return switch (expected) {
            case TEAM -> (failure == null && Long.valueOf(TEAM_ID).equals(result) && orgCalls == 0)
                    ? null : "結果=" + describe(result, failure) + " teamCalls=" + teamCalls + " orgCalls=" + orgCalls;
            case ORGANIZATION -> (failure == null && Long.valueOf(ORG_ID).equals(result) && teamCalls == 0)
                    ? null : "結果=" + describe(result, failure) + " teamCalls=" + teamCalls + " orgCalls=" + orgCalls;
            case REJECT -> (failure != null && teamCalls == 0 && orgCalls == 0)
                    ? null : "結果=" + describe(result, failure) + " teamCalls=" + teamCalls + " orgCalls=" + orgCalls;
        };
    }

    private static String describe(Object result, Throwable failure) {
        return failure != null ? failure.getClass().getSimpleName() : String.valueOf(result);
    }

    /** テスト側の独立判定。パターン上で変数の直前セグメントがリテラル teams/organizations の @PathVariable だけ許可。 */
    private static Expected oracle(MethodParameter parameter, String pattern) {
        PathVariable pathVariable = parameter.getParameterAnnotation(PathVariable.class);
        if (pathVariable == null) {
            return Expected.REJECT;
        }
        String name = !pathVariable.name().isEmpty() ? pathVariable.name()
                : !pathVariable.value().isEmpty() ? pathVariable.value() : parameter.getParameterName();
        String[] segments = pattern.split("/");
        for (int i = 1; i < segments.length; i++) {
            if (variableName(segments[i]) != null && variableName(segments[i]).equals(name)) {
                String previous = segments[i - 1];
                if ("teams".equals(previous)) {
                    return Expected.TEAM;
                }
                if ("organizations".equals(previous)) {
                    return Expected.ORGANIZATION;
                }
                return Expected.REJECT;
            }
        }
        return Expected.REJECT;
    }

    /** セグメントが {@code {name}} / {@code {name:regex}} 全体ならその名前、それ以外は null。 */
    private static String variableName(String segment) {
        if (!segment.startsWith("{") || !segment.endsWith("}")) {
            return null;
        }
        String body = segment.substring(1, segment.length() - 1);
        int colon = body.indexOf(':');
        return colon >= 0 ? body.substring(0, colon) : body;
    }

    private static void bindRequest(String pattern) {
        Map<String, String> variables = new HashMap<>();
        StringBuilder uri = new StringBuilder();
        for (String segment : pattern.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            String name = variableName(segment);
            String value = name == null ? segment : SLUG;
            if (name != null) {
                variables.put(name, value);
            }
            uri.append('/').append(value);
        }
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri.toString());
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, variables);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static Set<String> patterns(Class<?> controller, RequestMapping methodMapping) {
        RequestMapping typeMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
        String[] typePaths = typeMapping == null || typeMapping.path().length == 0 ? new String[] {""} : typeMapping.path();
        String[] methodPaths = methodMapping.path().length == 0 ? new String[] {""} : methodMapping.path();
        Set<String> result = new LinkedHashSet<>();
        for (String typePath : typePaths) {
            for (String methodPath : methodPaths) {
                String combined = PATHS.combine(typePath, methodPath);
                result.add(combined.startsWith("/") ? combined : "/" + combined);
            }
        }
        return result;
    }

    /** 本番クラスパス（テスト出力を除く）の @Controller。 */
    private static List<Class<?>> productionControllers() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<Class<?>> controllers = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(BASE_PACKAGE)) {
            Class<?> type = ClassUtils.forName(definition.getBeanClassName(), ScopeSlugAllowlistControllerScanGuardTest.class.getClassLoader());
            CodeSource source = type.getProtectionDomain().getCodeSource();
            URL location = source == null ? null : source.getLocation();
            if (location != null && location.getPath().contains("/test/")) {
                continue;
            }
            controllers.add(type);
        }
        assertThat(controllers).as("本番コントローラが走査できる").hasSizeGreaterThan(100);
        return controllers;
    }
}
