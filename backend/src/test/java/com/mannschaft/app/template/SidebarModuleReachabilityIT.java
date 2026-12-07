package com.mannschaft.app.template;

import com.mannschaft.app.template.repository.*;
import com.mannschaft.app.template.service.ModuleService;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.MySQLContainer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

/** サイドバーの各条件が通常のスコープ利用者に対して成立可能かを実シードで検証する。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SidebarModuleReachabilityIT {
    private static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("sidebar_guard").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");
    static { mysql.start(); }
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
    }
    @MockitoBean org.springframework.data.redis.core.StringRedisTemplate redisTemplate;
    @Autowired ModuleService service;
    @Autowired TeamEnabledModuleRepository teamEnabledModules;
    @Autowired OrganizationEnabledModuleRepository organizationEnabledModules;
    private static final long EMPTY_SCOPE_ID = Long.MAX_VALUE;
    private Map<String, Definition> definitions;
    private Map<String, Boolean> teamDefaults;
    private Map<String, Boolean> orgDefaults;

    record Definition(String type, boolean active, Map<String, Boolean> availability) { }
    record Item(String label, String path, String module, String role, String access) { }

    @BeforeAll
    void migrate() throws Exception {
        definitions = new HashMap<>();
        try (Connection c = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT slug, module_type, is_active FROM module_definitions WHERE deleted_at IS NULL")) {
            while (rs.next()) {
                String slug = rs.getString("slug");
                String type = rs.getString("module_type");
                boolean active = rs.getBoolean("is_active");
                definitions.put(slug, new Definition(type, active, new HashMap<>()));

            }
        }
        try (Connection c = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT d.slug, a.level, a.is_available FROM module_level_availability a JOIN module_definitions d ON d.id = a.module_id WHERE d.deleted_at IS NULL")) {
            while (rs.next()) definitions.get(rs.getString(1)).availability().put(rs.getString(2), rs.getBoolean(3));
        }
        assertThat(teamEnabledModules.findByTeamId(EMPTY_SCOPE_ID)).isEmpty();
        assertThat(organizationEnabledModules.findByOrganizationId(EMPTY_SCOPE_ID)).isEmpty();
        teamDefaults = service.getTeamModules(EMPTY_SCOPE_ID).stream().collect(Collectors.toMap(x -> x.getModuleSlug(), x -> x.getIsEnabled()));
        orgDefaults = service.getOrganizationModules(EMPTY_SCOPE_ID).stream().collect(Collectors.toMap(x -> x.getModuleSlug(), x -> x.getIsEnabled()));
    }


    @Test void actualSidebars() throws Exception {
        verifyVisibilityContract();
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            List<Item> items = readItems(scope);
            assertThat(items).as(scope + " の項目").isNotEmpty();
            if (items.stream().anyMatch(item -> "shift-budget-view".equals(item.access()))) {
                Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
                assertThat(Files.readString(root.resolve("frontend/app/components/BaseSidebar.vue")))
                        .contains("item.access === 'shift-budget-view'");
            }
            assertThat(items.stream().filter(i -> i.module() != null).count()).isPositive();
            assertThat(problems(scope, items, definitions, scope.equals("TEAM") ? teamDefaults : orgDefaults)).isEmpty();
        }
    }

    @Test void actualDefinitionMutationIsDetected() throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String source = Files.readString(root.resolve("frontend/app/components/TeamSidebar.vue"));
        String mutated = source.replaceFirst("moduleSlug: 'chat'", "moduleSlug: 'unknown_guard_slug'");
        assertThat(mutated).isNotEqualTo(source);
        String base = Files.readString(root.resolve("frontend/app/components/BaseSidebar.vue"));
        verifyModuleLoading(base);
        String inverted = base.replace("filter(module => module.isEnabled)", "filter(module => !module.isEnabled)");
        assertThat(inverted).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyModuleLoading(inverted)).isInstanceOf(AssertionError.class);
        verifyModuleVisibility(base);
        String reversedCheck = base.replace("!enabledSlugs.value.has(item.moduleSlug)", "enabledSlugs.value.has(item.moduleSlug)");
        assertThat(reversedCheck).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyModuleVisibility(reversedCheck)).isInstanceOf(AssertionError.class);
        assertThat(problems("TEAM", parseItems("fixture", mutated), definitions, teamDefaults))
                .anyMatch(message -> message.contains("chat") && message.contains("unknown_guard_slug"));
    }

    @Test void mutationsAndControls() {
        Map<String, Definition> defs = Map.of("optional", new Definition("OPTIONAL", true, Map.of("TEAM", false)),
                "default", new Definition("DEFAULT", true, Map.of("TEAM", false)));
        Item optional = new Item("optional link", "x", "optional", "MEMBER", null);
        Item standard = new Item("default link", "x", "default", "MEMBER", null);
        assertThat(problems("TEAM", List.of(optional), defs, Map.of())).anyMatch(x -> x.contains("optional link") && x.contains("optional"));
        assertThat(problems("ORGANIZATION", List.of(optional), defs, Map.of())).isEmpty(); // 未設定は許可
        assertThat(problems("TEAM", List.of(standard), defs, Map.of("default", true))).isEmpty();
        assertThat(problems("TEAM", List.of(standard), defs, Map.of())).isNotEmpty();
        assertThat(problems("TEAM", List.of(standard), defs, Map.of("default", false))).isNotEmpty();
        assertThat(problems("TEAM", List.of(new Item("bad role", "x", null, "SYSTEM_ADMIN", null)), defs, Map.of())).isNotEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("bad access", "x", null, "MEMBER", "unknown-access")), defs, Map.of())).isNotEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("org shift", "x", null, "MEMBER", "shift-manage")), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("access precedence", "x", "optional", "ADMIN", "scope-admin")), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isNotEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isEmpty();
        assertThatThrownBy(() -> parseItems("fixture", "items: [\n{ path: 'x', labelKey: 'x', moduleSlug: null, requiredRole: 'MEMBER' },\n]"))
                .isInstanceOf(AssertionError.class);
    }

    private List<String> problems(String scope, List<Item> items, Map<String, Definition> defs, Map<String, Boolean> enabled) {
        List<String> errors = new ArrayList<>();
        for (Item item : items) {
            String prefix = scope + " " + item.label() + " (" + item.path() + ") module=" + item.module() + ": ";
            if ("shift-budget-view".equals(item.access())) {
                if (!scope.equals("ORGANIZATION")) errors.add(prefix + "組織限定の access");
            } else if (item.access() != null) {
                if (!Set.of("scope-admin", "shift-manage", "shift-hourly-rate", "loyalty-operate").contains(item.access())) errors.add(prefix + "access が通常ロールで成立しない");
                continue; // BaseSidebar は access で早期 return する
            }
            if (!Set.of("MEMBER", "DEPUTY_ADMIN", "ADMIN").contains(item.role())) errors.add(prefix + "通常ロールで成立しない");
            if (item.module() == null) continue;
            Definition d = defs.get(item.module());
            if (d == null || !d.active()) errors.add(prefix + "定義なし又は無効");
            else if (d.type().equals("OPTIONAL")) {
                if (Boolean.FALSE.equals(d.availability().get(scope))) errors.add(prefix + "このスコープでは有効化不可");
            } else if (d.type().equals("DEFAULT")) {
                if (!Boolean.TRUE.equals(enabled.get(item.module()))) errors.add(prefix + "サービス応答に有効な DEFAULT がない");
            } else errors.add(prefix + "未認識の種別 " + d.type());
        }
        return errors;
    }

    /** 本番の分岐順序と access 種別がモデルの前提と一致すること。 */
    private void verifyVisibilityContract() throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String source = Files.readString(root.resolve("frontend/app/components/BaseSidebar.vue"));
        String[] start = source.split(Pattern.quote("function isItemVisible(item: SidebarItem): boolean {"), -1);
        assertThat(start).hasSize(2);
        String[] end = start[1].split(Pattern.quote("// カテゴリ表示判定"), -1);
        assertThat(end).hasSize(2);
        String body = end[0];
        List<String> orderedBranches = List.of("featureVisibility.isVisible(feature)",
                "item.access === 'scope-admin'", "item.access === 'shift-manage'",
                "item.access === 'shift-hourly-rate'", "item.access === 'loyalty-operate'",
                "item.gateKey !== undefined", "roleName.value === 'SYSTEM_ADMIN'",
                "!isMember.value", "item.moduleSlug !== null", "props.memberLensActive",
                "item.requiredRole === 'DEPUTY_ADMIN'", "item.requiredRole === 'ADMIN'");
        int position = 0;
        for (String branch : orderedBranches) {
            int next = body.indexOf(branch, position);
            assertThat(next).as("表示分岐の順序: " + branch).isGreaterThanOrEqualTo(position);
            position = next + branch.length();
        }
        Matcher access = Pattern.compile("item\\.access\\s*===\\s*'([^']+)'").matcher(body);
        Set<String> branches = new HashSet<>();
        while (access.find()) branches.add(access.group(1));
        assertThat(branches).contains("scope-admin", "shift-manage", "shift-hourly-rate", "loyalty-operate")
                .allMatch(branch -> Set.of("scope-admin", "shift-manage", "shift-hourly-rate", "loyalty-operate", "shift-budget-view").contains(branch));
        if (branches.contains("shift-budget-view")) {
            assertThat(body).contains("props.scopeType !== 'organization'", "can('BUDGET_VIEW')");
            assertThat(body.indexOf("item.access === 'shift-budget-view'")).isGreaterThan(body.indexOf("item.gateKey !== undefined"));
        }
        verifyModuleLoading(source);
        verifyModuleVisibility(source);
    }

    private void verifyModuleVisibility(String source) {
        assertThat(source.replaceAll("\\s+", " ")).contains(
                "if (item.moduleSlug !== null && !enabledSlugs.value.has(item.moduleSlug)) return false");
    }

    private void verifyModuleLoading(String source) {
        String compact = source.replaceAll("\\s+", " ");
        assertThat(compact).contains("if (roleName.value !== 'SYSTEM_ADMIN' || props.memberLensActive)",
                "props.scopeType === 'organization' ? await getOrganizationModules(props.scopeId) : (await getTeamModules(props.scopeId)).data",
                "modules.filter(module => module.isEnabled).map(module => module.moduleSlug)");
    }

    private List<Item> readItems(String scope) throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String name = scope.equals("TEAM") ? "TeamSidebar.vue" : "OrganizationSidebar.vue";
        String source = Files.readString(root.resolve("frontend/app/components/" + name));
        return parseItems(name, source);
    }

    private List<Item> parseItems(String name, String source) {
        List<Item> items = new ArrayList<>();
        Matcher objects = Pattern.compile("\\{\\s*labelKey:[^\\n]*\\}").matcher(source);
        while (objects.find()) {
            String object = objects.group();
            items.add(new Item(field(object, "labelKey", false), field(object, "path", false),
                    field(object, "moduleSlug", false), field(object, "requiredRole", false), field(object, "access", true)));
        }
        Matcher arrays = Pattern.compile("items\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL).matcher(source);
        int declared = 0;
        while (arrays.find()) {
            String withoutComments = arrays.group(1).replaceAll("(?m)//.*$", "");
            for (String line : withoutComments.lines().map(String::trim).filter(line -> !line.isEmpty()).toList()) {
                assertThat(line).as(name + " の未認識の項目定義").startsWith("{ labelKey:").endsWith("},");
            }
            Matcher labels = Pattern.compile("\\blabelKey\\s*:").matcher(withoutComments);
            while (labels.find()) declared++;
        }
        assertThat(declared).as(name + " の全項目を抽出する").isPositive().isEqualTo(items.size());
        return items;
    }
    private String field(String object, String key, boolean nullable) {
        Matcher m = Pattern.compile("\\b" + key + "\\s*:\\s*(?:'([^']*)'|(null))").matcher(object);
        if (!m.find()) {
            if (nullable && !object.matches("(?s).*\\b" + key + "\\s*:.*")) return null;
            throw new AssertionError("未認識の項目定義: " + key + " " + object);
        }
        return m.group(1);
    }
}
