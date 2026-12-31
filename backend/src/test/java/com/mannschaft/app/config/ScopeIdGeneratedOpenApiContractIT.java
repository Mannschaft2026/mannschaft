package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261020-1559 AC-A2・A3（AC-A5 (a)(b) の移し先）: 正準スコープ型のパス変数の OpenAPI 契約を、
 * <b>起動中のアプリが springdoc で生成した</b> {@code /v3/api-docs} を本番の Controller の反射と突き合わせて検査する。
 *
 * <p>コミット済みの {@code docs/openapi.json} は読まない。Java 側の変異（旧 Customizer の復活など）は
 * 生成し直した文書にしか現れないため（AC-A4）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1559: 生成した OpenAPI の正準スコープ型パス変数の契約")
class ScopeIdGeneratedOpenApiContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    /** URL（パターン × HTTP メソッド）に展開した 1 件分のパス変数。 */
    private record Variable(String handler, String path, String httpMethod, String name, Class<?> type) {
        private String label() {
            return httpMethod.toUpperCase() + " " + path + " {" + name + "} (" + handler + ")";
        }
    }

    private record Inventory(int entries, int canonicalEntries, int canonicalParameters,
                             List<Variable> canonical, List<Variable> others, Set<String> canonicalOperations) {
    }

    @Test
    @DisplayName("AC-A2: 母数は入口106・正準型を持つ入口105・引数123・URL展開後の変数133")
    void 母数を固定する() {
        Inventory inventory = inventory();

        assertSoftly(softly -> {
            softly.assertThat(inventory.entries()).as("正準型を使う Controller の全入口").isEqualTo(106);
            softly.assertThat(inventory.canonicalEntries()).as("正準型の引数を持つ入口").isEqualTo(105);
            softly.assertThat(inventory.canonicalParameters()).as("正準型の引数").isEqualTo(123);
            softly.assertThat(inventory.canonical()).as("URL 展開後の正準型の変数").hasSize(133);
        });
    }

    @Test
    @DisplayName("AC-A2: URL展開後の133変数はすべて、同じ名前の必須パス変数で、string・format無し")
    void 正準型の変数はすべてformat無しのstringである() throws Exception {
        JsonNode paths = generatedPaths();
        Inventory inventory = inventory();

        List<String> violations = new ArrayList<>();
        for (Variable variable : inventory.canonical()) {
            JsonNode parameter = pathParameter(paths, variable);
            if (parameter == null) {
                violations.add(variable.label() + " → 生成物にパス変数が無い");
                continue;
            }
            String actual = describe(parameter.path("schema"));
            if (!"string".equals(actual)) {
                violations.add(variable.label() + " → " + actual);
            }
            if (!parameter.path("required").asBoolean(false)) {
                violations.add(variable.label() + " → required でない");
            }
        }

        assertThat(inventory.canonical()).as("走査が空振りしていない").hasSize(133);
        assertThat(violations).as("string・format 無し・必須でない正準型の変数（%d件）", violations.size()).isEmpty();
    }

    @Test
    @DisplayName("AC-A2: 組織付きURLの orgId は必須で、チームだけのURLに orgId は無い")
    void チームだけのURLにorgIdは無い() throws Exception {
        JsonNode paths = generatedPaths();

        List<String> violations = new ArrayList<>();
        int teamOnly = 0;
        int withOrg = 0;
        for (String operation : inventory().canonicalOperations()) {
            String[] parts = operation.split(" ", 2);
            JsonNode orgId = null;
            for (JsonNode parameter : paths.path(parts[1]).path(parts[0]).path("parameters")) {
                if ("orgId".equals(parameter.path("name").asText())) {
                    orgId = parameter;
                }
            }
            if (parts[1].contains("{orgId}")) {
                withOrg++;
                if (orgId == null || !"path".equals(orgId.path("in").asText())
                        || !orgId.path("required").asBoolean(false)) {
                    violations.add(operation + " → orgId が必須パス変数でない: " + orgId);
                }
            } else if (parts[1].startsWith("/api/v1/teams/")) {
                teamOnly++;
                if (orgId != null) {
                    violations.add(operation + " → チームだけの URL に orgId がある: " + orgId);
                }
            }
        }

        assertThat(withOrg).isPositive();
        assertThat(teamOnly).isPositive();
        assertThat(violations).isEmpty();
    }

    @Test
    @DisplayName("AC-A3: 正準型でないパス変数は、生成物でも Java の型のまま（applyTemplate の4つの Long・membershipId・String 等）")
    void 正準型でない変数は元の型のままである() throws Exception {
        JsonNode paths = generatedPaths();
        Inventory inventory = inventory();

        List<String> violations = new ArrayList<>();
        Set<String> verified = new TreeSet<>();
        for (Variable variable : inventory.others()) {
            String expected = expectedSchema(variable.type());
            if (expected == null) {
                violations.add(variable.label() + " → 期待値の無い型 " + variable.type().getName());
                continue;
            }
            JsonNode parameter = pathParameter(paths, variable);
            String actual = parameter == null ? "生成物に無い" : describe(parameter.path("schema"));
            if (!expected.equals(actual)) {
                violations.add(variable.label() + " → 期待 " + expected + " / 実際 " + actual);
            }
            verified.add(variable.handler() + "#" + variable.name() + ":" + variable.type().getSimpleName());
        }

        assertThat(violations).isEmpty();
        assertThat(inventory.others())
                .filteredOn(v -> v.handler().equals("TournamentEntryTemplateController.applyTemplate"))
                .as("applyTemplate は Long の4変数").hasSize(4)
                .allSatisfy(v -> assertThat(v.type()).isEqualTo(Long.class));
        assertThat(verified).contains(
                "TeamOrgApplicationController.withdraw#membershipId:Long",
                "TeamOrgInviteController.accept#membershipId:Long",
                "TeamOrgInviteController.decline#membershipId:Long",
                "TeamOrgAffiliationRestrictionController.lift#restrictionId:UUID",
                "TeamOrgMembershipLeaveController.leave#orgSlug:String");
    }

    // =====================================================================
    // 内部
    // =====================================================================

    private Inventory inventory() {
        Map<RequestMappingInfo, HandlerMethod> all = handlerMapping.getHandlerMethods();
        Set<Class<?>> targets = all.values().stream()
                .filter(handler -> handler.getBeanType().getName().startsWith("com.mannschaft.app."))
                .filter(handler -> canonicalCount(handler.getMethod()) > 0)
                .map(HandlerMethod::getBeanType)
                .collect(Collectors.toSet());

        Set<Method> entries = new LinkedHashSet<>();
        Set<Method> canonicalEntries = new LinkedHashSet<>();
        Map<String, Variable> canonical = new LinkedHashMap<>();
        Map<String, Variable> others = new LinkedHashMap<>();
        Set<String> canonicalOperations = new TreeSet<>();

        all.forEach((info, handler) -> {
            if (!targets.contains(handler.getBeanType())) {
                return;
            }
            Method method = handler.getMethod();
            entries.add(method);
            if (canonicalCount(method) > 0) {
                canonicalEntries.add(method);
            }
            assertThat(info.getMethodsCondition().getMethods()).as("HTTP メソッド %s", method).hasSize(1);
            RequestMethod httpMethod = info.getMethodsCondition().getMethods().iterator().next();
            String verb = httpMethod.name().toLowerCase();
            for (String pattern : info.getPatternValues()) {
                if (canonicalCount(method) > 0) {
                    canonicalOperations.add(verb + " " + pattern);
                }
                for (int i = 0; i < method.getParameterCount(); i++) {
                    MethodParameter parameter = new MethodParameter(method, i);
                    parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
                    PathVariable annotation = parameter.getParameterAnnotation(PathVariable.class);
                    if (annotation == null) {
                        continue;
                    }
                    String name = !annotation.name().isEmpty() ? annotation.name()
                            : !annotation.value().isEmpty() ? annotation.value() : parameter.getParameterName();
                    if (!pattern.contains("{" + name + "}")) {
                        continue;
                    }
                    Variable variable = new Variable(
                            handler.getBeanType().getSimpleName() + "." + method.getName(),
                            pattern, verb, name, parameter.getParameterType());
                    (isCanonical(variable.type()) ? canonical : others).put(verb + " " + pattern + " " + name, variable);
                }
            }
        });

        int canonicalParameters = entries.stream().mapToInt(ScopeIdGeneratedOpenApiContractIT::canonicalCount).sum();
        return new Inventory(entries.size(), canonicalEntries.size(), canonicalParameters,
                List.copyOf(canonical.values()), List.copyOf(others.values()), canonicalOperations);
    }

    private static int canonicalCount(Method method) {
        return (int) Arrays.stream(method.getParameterTypes())
                .filter(ScopeIdGeneratedOpenApiContractIT::isCanonical)
                .count();
    }

    private static boolean isCanonical(Class<?> type) {
        return type == OrgScopeId.class || type == TeamScopeId.class;
    }

    private JsonNode generatedPaths() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse().getContentAsString();
        JsonNode paths = objectMapper.readTree(body).path("paths");
        assertThat(paths.size()).as("生成した OpenAPI の paths").isGreaterThan(100);
        return paths;
    }

    private static JsonNode pathParameter(JsonNode paths, Variable variable) {
        for (JsonNode parameter : paths.path(variable.path()).path(variable.httpMethod()).path("parameters")) {
            if (variable.name().equals(parameter.path("name").asText())
                    && "path".equals(parameter.path("in").asText())) {
                return parameter;
            }
        }
        return null;
    }

    /** {@code type} または {@code type/format}。 */
    private static String describe(JsonNode schema) {
        if (schema.has("$ref")) {
            return schema.path("$ref").asText();
        }
        String type = schema.path("type").isTextual() ? schema.path("type").asText() : schema.path("type").toString();
        return schema.has("format") ? type + "/" + schema.path("format").asText() : type;
    }

    private static String expectedSchema(Class<?> type) {
        if (type == Long.class || type == long.class) {
            return "integer/int64";
        }
        if (type == Integer.class || type == int.class) {
            return "integer/int32";
        }
        if (type == UUID.class) {
            return "string/uuid";
        }
        if (type == String.class) {
            return "string";
        }
        if (type.isEnum()) {
            return "string";
        }
        return null;
    }
}
