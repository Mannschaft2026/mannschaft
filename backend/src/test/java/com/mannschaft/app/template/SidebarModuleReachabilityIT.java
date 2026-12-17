package com.mannschaft.app.template;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.template.repository.*;
import com.mannschaft.app.template.service.ModuleService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

/**
 * サイドバーの各条件が通常のスコープ利用者に対して成立可能かを実シードで検証する。
 *
 * <p>項目定義は TeamSidebar / OrganizationSidebar の {@code { labelKey: ... }} 行に加え、管理系項目の
 * 展開 {@code ...adminItems('<key>'),}（CMP-260902-1016）を扱う。展開は共通定義
 * {@code useScopeAdminMenuItems.ts} の {@code adminPageItem(...)} / {@code settingsItem(...)} 呼び出しから
 * 該当キーの項目（スコープ別: {@code if (isTeam)} 限定の項目は組織側では生成されず、{@code isTeam ? A : B} のロールは
 * 対象スコープの値。コメントアウトされた呼び出しは無視する）（path・moduleSlug・requiredRole・access）を取り出して同じ検査にかける。
 * 共通定義に無いキー・形式を解釈できない呼び出しは「未認識」として失敗させる（検査は緩めない）。</p>
 *
 * <p>共通定義の項目生成部（{@code getScopeAdminMenuItems} 本体）で番人が解釈できるスコープ条件の形式は次だけ（安全側＝fail-closed）:
 * 無条件の呼び出し（{@code items.push(settingsItem(...))} / 配列要素の {@code adminPageItem(...)}）、同じ行の
 * {@code if (isTeam) items.push(settingsItem(...))} / {@code if (!isTeam) items.push(settingsItem(...))}、ロール指定の
 * {@code isTeam ? 'A' : 'B'}、/admin/* 群を囲む {@code if (isValidNumericId(scope.numericScopeId)) \{}。
 * 改行・ブロック {@code \{}、{@code else}、三項・{@code &&} によるスコープ分岐、その他の {@code if (} / {@code isTeam} /
 * {@code scope.scopeType} の使用は「未認識のスコープ条件」として赤にする（黙って両スコープ扱いにしない）。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SidebarModuleReachabilityIT extends AbstractFlywaySchemaIntegrationTest {
    @Autowired DataSource dataSource;
    @Autowired ModuleService service;
    @Autowired TeamEnabledModuleRepository teamEnabledModules;
    @Autowired OrganizationEnabledModuleRepository organizationEnabledModules;
    private static final long EMPTY_SCOPE_ID = Long.MAX_VALUE;
    /** 領収書の管理（CMP-261208-1107）の access 種別。 */
    private static final String RECEIPT_MANAGE_ACCESS = "receipt-manage";
    /** 管理系項目の共通定義（TeamSidebar / OrganizationSidebar が adminItems で展開する）。 */
    private static final String SHARED_ADMIN_MENU_SOURCE = "frontend/app/composables/useScopeAdminMenuItems.ts";
    private Map<String, Definition> definitions;
    private Map<String, Boolean> teamDefaults;
    private Map<String, Boolean> orgDefaults;

    record Definition(String type, boolean active, Map<String, Boolean> availability) { }
    record Item(String label, String path, String module, String role, String access) { }

    @BeforeAll
    void migrate() throws Exception {
        definitions = new HashMap<>();
        try (Connection c = dataSource.getConnection();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT slug, module_type, is_active FROM module_definitions WHERE deleted_at IS NULL")) {
            while (rs.next()) {
                String slug = rs.getString("slug");
                String type = rs.getString("module_type");
                boolean active = rs.getBoolean("is_active");
                definitions.put(slug, new Definition(type, active, new HashMap<>()));

            }
        }
        try (Connection c = dataSource.getConnection();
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
                assertThat(Files.readString(root.resolve(VISIBILITY_SOURCE)))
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
        // モジュール有効状態の取得は BaseSidebar、項目の表示判定は useSidebarItemVisibility（CMP-260902-1016）に実体がある。
        String base = Files.readString(root.resolve("frontend/app/components/BaseSidebar.vue"));
        verifyModuleLoading(base);
        String inverted = base.replace("filter(module => module.isEnabled)", "filter(module => !module.isEnabled)");
        assertThat(inverted).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyModuleLoading(inverted)).isInstanceOf(AssertionError.class);
        verifyBaseSidebarDelegation(base);
        String bypassDropped = base.replace("operatorBypass: roleName.value === 'SYSTEM_ADMIN' && !props.memberLensActive", "operatorBypass: true");
        assertThat(bypassDropped).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyBaseSidebarDelegation(bypassDropped)).isInstanceOf(AssertionError.class);
        String visibility = Files.readString(root.resolve(VISIBILITY_SOURCE));
        verifyModuleVisibility(visibility);
        String reversedCheck = visibility.replace("!ctx.enabledModuleSlugs.has(item.moduleSlug)", "ctx.enabledModuleSlugs.has(item.moduleSlug)");
        assertThat(reversedCheck).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyModuleVisibility(reversedCheck)).isInstanceOf(AssertionError.class);
        // 分岐の順序の変異（機能ゲートを後ろへ動かす）も検出できること
        String gate = "  if (!ctx.isFeatureVisible(feature)) return false\n";
        assertThat(visibility).contains(gate);
        String reordered = visibility.replace(gate, "").replace("  if (item.access === 'scope-admin')", gate + "  if (item.access === 'scope-admin')");
        assertThat(reordered).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(reordered)).isInstanceOf(AssertionError.class);
        String shared = Files.readString(root.resolve(SHARED_ADMIN_MENU_SOURCE));
        assertThat(problems("TEAM", parseItems("fixture", mutated, shared), definitions, teamDefaults))
                .anyMatch(message -> message.contains("chat") && message.contains("unknown_guard_slug"));
        // 展開経由の項目（共通定義側）の変異も検出できること: モジュール指定の差し替え
        String sharedMutated = shared.replace("'payment', 'DEPUTY_ADMIN', 'receipt-manage'", "'unknown_guard_slug', 'DEPUTY_ADMIN', 'receipt-manage'");
        assertThat(sharedMutated).isNotEqualTo(shared);
        assertThat(problems("TEAM", parseItems("fixture", source, sharedMutated), definitions, teamDefaults))
                .anyMatch(message -> message.contains("receipts") && message.contains("unknown_guard_slug"));
        // 展開の解決不能（共通定義に無いキー）は未認識として失敗する
        String unknownKey = source.replaceFirst("\\.\\.\\.adminItems\\('receipts'\\)", "...adminItems('no-such-key')");
        assertThat(unknownKey).isNotEqualTo(source);
        assertThatThrownBy(() -> parseItems("fixture", unknownKey, shared)).isInstanceOf(AssertionError.class);
        // 組織側にチーム限定キー（shift）を展開すると、共通定義がそのスコープで生成しないため失敗する
        String orgSource = Files.readString(root.resolve("frontend/app/components/OrganizationSidebar.vue"));
        assertThatCode(() -> parseItems("fixture", "ORGANIZATION", orgSource, shared)).doesNotThrowAnyException();
        String orgWithTeamOnly = orgSource.replaceFirst("(\\.\\.\\.adminItems\\('[^']+'\\),)", "$1\n      ...adminItems('shift'),");
        assertThat(orgWithTeamOnly).isNotEqualTo(orgSource);
        assertThatThrownBy(() -> parseItems("fixture", "ORGANIZATION", orgWithTeamOnly, shared)).isInstanceOf(AssertionError.class);
        // 共通定義の項目をコメントアウトすると解決できず失敗する（// 行・/* */ の両方。総数検査もコメントを数えない）
        String commented = shared.replace("      adminPageItem('receipts',", "      // adminPageItem('receipts',");
        assertThat(commented).isNotEqualTo(shared);
        assertThatThrownBy(() -> parseItems("fixture", source, commented)).isInstanceOf(AssertionError.class);
        String blockCommented = shared.replace("      adminPageItem('receipt-settings',", "      /* adminPageItem('receipt-settings',")
                .replace("page('/admin/receipt-settings'), 'payment', 'DEPUTY_ADMIN'),", "page('/admin/receipt-settings'), 'payment', 'DEPUTY_ADMIN'), */");
        assertThat(blockCommented).isNotEqualTo(shared);
        assertThat(parseSharedAdminItems(blockCommented).get("TEAM")).doesNotContainKey("receipt-settings");
        // 解釈できないスコープ条件は黙って両スコープ扱いにせず赤にする（fail-closed）
        String settingsLine = "  items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))";
        assertThat(shared).contains("  if (!isTeam) items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))");
        String guarded = "  if (!isTeam) items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))";
        String blockForm = shared.replace(guarded, "  if (!isTeam) {\n" + settingsLine + "\n  }");
        assertThat(blockForm).isNotEqualTo(shared);
        assertThatThrownBy(() -> parseSharedAdminItems(blockForm)).isInstanceOf(AssertionError.class);
        String nextLineForm = shared.replace(guarded, "  if (!isTeam)\n" + settingsLine);
        assertThat(nextLineForm).isNotEqualTo(shared);
        assertThatThrownBy(() -> parseSharedAdminItems(nextLineForm)).isInstanceOf(AssertionError.class);
        String elseForm = shared.replace(guarded, "  if (isTeam) items.push(settingsItem('x', 'operations', 'a.b', 'pi pi-x', 'ADMIN'))\n  else items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))");
        assertThatThrownBy(() -> parseSharedAdminItems(elseForm)).isInstanceOf(AssertionError.class);
        String andForm = shared.replace(guarded, "  !isTeam && items.push(settingsItem('notification-credits', 'communication', 'notificationCredit.title', 'pi pi-bell', 'ADMIN'))");
        assertThatThrownBy(() -> parseSharedAdminItems(andForm)).isInstanceOf(AssertionError.class);
        // 共通定義を読めない（空）場合も展開が解決できず失敗する
        assertThatThrownBy(() -> parseItems("fixture", source, "")).isInstanceOf(AssertionError.class);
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
        // CMP-261207-0833: ブログ設定の content-manage（ADMIN／MANAGE_CONTENT 付き DEPUTY_ADMIN）は両スコープで成立する。
        assertThat(problems("TEAM", List.of(new Item("blog settings", "x", null, "DEPUTY_ADMIN", "content-manage")), defs, Map.of())).isEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("blog settings", "x", null, "DEPUTY_ADMIN", "content-manage")), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("access precedence", "x", "optional", "ADMIN", "scope-admin")), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isNotEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isEmpty();
        // 領収書の access はモジュール到達性を引き続き検証する（早期 return 扱いにしない）
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", "optional", "DEPUTY_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of()))
                .anyMatch(x -> x.contains("receipt") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", "default", "DEPUTY_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of("default", true))).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", null, "SYSTEM_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of())).isNotEmpty();
        assertThatThrownBy(() -> parseItems("fixture", "items: [\n{ path: 'x', labelKey: 'x', moduleSlug: null, requiredRole: 'MEMBER' },\n]"))
                .isInstanceOf(AssertionError.class);
    }

    private List<String> problems(String scope, List<Item> items, Map<String, Definition> defs, Map<String, Boolean> enabled) {
        List<String> errors = new ArrayList<>();
        for (Item item : items) {
            String prefix = scope + " " + item.label() + " (" + item.path() + ") module=" + item.module() + ": ";
            if ("shift-budget-view".equals(item.access())) {
                if (!scope.equals("ORGANIZATION")) errors.add(prefix + "組織限定の access");
            } else if (RECEIPT_MANAGE_ACCESS.equals(item.access())) {
                // 領収書（CMP-261208-1107）: BaseSidebar はこの分岐の中でもモジュール有効判定を行うため、
                // 早期 return 扱いにせず、通常ロールとモジュール到達性を下で検証する。
            } else if (item.access() != null) {
                if (!Set.of("scope-admin", "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate").contains(item.access())) errors.add(prefix + "access が通常ロールで成立しない");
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

    /** 項目の表示判定の実体（BaseSidebar と管理メニューが共有する純関数。CMP-260902-1016）。 */
    private static final String VISIBILITY_SOURCE = "frontend/app/composables/useSidebarItemVisibility.ts";
    private static final String VISIBILITY_FUNCTION = "export function isSidebarItemVisible(item: SidebarItem, ctx: SidebarItemVisibilityContext): boolean {";

    /**
     * 機能ゲート・範囲外の閉鎖の分岐（先行リリース A4-2・CMP-261201-2347）。リンク項目はスコープの絶対パス（ctx.linkTo）を
     * 組み立てて共通部品 isRouteAvailable で判定する（タブ遷移項目は linkTo が null）。
     * 否定形で return false する分岐であること（ゲートが閉なら以降の分岐に進まず隠す）まで含めて固定する。
     */
    private static final String ROUTE_GATE_BRANCH = "if (to !== null && !ctx.isRouteAvailable(to)) return false";

    /** 表示判定の関数本体（isSidebarItemVisible の波括弧が閉じるまで）を取り出す。 */
    private String visibilityBody(String source) {
        String[] start = source.split(Pattern.quote(VISIBILITY_FUNCTION), -1);
        assertThat(start).as("isSidebarItemVisible の定義").hasSize(2);
        int close = start[1].indexOf("\n}\n");
        assertThat(close).as("isSidebarItemVisible の終端").isPositive();
        return start[1].substring(0, close);
    }

    /** 分岐の評価順序（同一の順序契約。BaseSidebar から useSidebarItemVisibility へ移設しても弱めない）。 */
    private void verifyVisibilityOrder(String source) {
        String body = visibilityBody(source);
        // 機能ゲート・範囲外の閉鎖（リンク先のパスから共通部品 isRouteAvailable で判定）は
        // access による個別判定より先に見る。先に access で確定させるとゲートが効かない（CMP-261014-1425）。
        List<String> orderedBranches = List.of("!ctx.isFeatureVisible(feature)",
                ROUTE_GATE_BRANCH,
                "item.access === 'scope-admin'", "item.access === 'shift-manage'",
                "item.access === 'content-manage'",
                "item.access === 'shift-hourly-rate'", "item.access === 'loyalty-operate'",
                "ctx.operatorBypass && !ctx.memberLensActive",
                "!isMember", "item.moduleSlug !== null", "ctx.memberLensActive",
                "item.requiredRole === 'DEPUTY_ADMIN'", "item.requiredRole === 'ADMIN'");
        int position = 0;
        for (String branch : orderedBranches) {
            int next = body.indexOf(branch, position);
            assertThat(next).as("表示分岐の順序: " + branch).isGreaterThanOrEqualTo(position);
            position = next + branch.length();
        }
    }

    /** BaseSidebar が共有判定へ委譲し、運営の素通しを「SYSTEM_ADMIN かつメンバーレンズでない」でだけ入力すること。 */
    private void verifyBaseSidebarDelegation(String base) {
        String compact = base.replaceAll("\\s+", " ");
        assertThat(compact).contains("return isSidebarItemVisible(item, {",
                "operatorBypass: roleName.value === 'SYSTEM_ADMIN' && !props.memberLensActive",
                "isFeatureVisible: featureVisibility.isVisible",
                "linkTo: item => (isLinkItem(item) ? itemLinkTo(item) : null)",
                "enabledModuleSlugs: enabledSlugs.value");
    }

    /** 本番の分岐順序と access 種別がモデルの前提と一致すること。 */
    private void verifyVisibilityContract() throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String source = Files.readString(root.resolve(VISIBILITY_SOURCE));
        String base = Files.readString(root.resolve("frontend/app/components/BaseSidebar.vue"));
        verifyVisibilityOrder(source);
        String body = visibilityBody(source);
        Matcher access = Pattern.compile("item\\.access\\s*===\\s*'([^']+)'").matcher(body);
        Set<String> branches = new HashSet<>();
        while (access.find()) branches.add(access.group(1));
        assertThat(branches).contains("scope-admin", "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate")
                .allMatch(branch -> Set.of("scope-admin", "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate", "shift-budget-view",
                        RECEIPT_MANAGE_ACCESS).contains(branch));
        if (branches.contains(RECEIPT_MANAGE_ACCESS)) verifyReceiptManageContract(body);
        if (branches.contains("shift-budget-view")) {
            assertThat(body).contains("ctx.scopeType !== 'organization'", "ctx.can('BUDGET_VIEW')");
            assertThat(body.indexOf("item.access === 'shift-budget-view'")).isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        }
        verifyBaseSidebarDelegation(base);
        verifyModuleLoading(base);
        verifyModuleVisibility(source);
    }

    /**
     * 領収書の access（CMP-261208-1107）の契約: 機能ゲートの後・SYSTEM_ADMIN の素通しより前で判定し
     * （スコープの管理者でない SYSTEM_ADMIN に出さない）、分岐内でメンバーレンズとモジュール有効を見て、
     * ADMIN か RECEIPT_MANAGE を持つ DEPUTY_ADMIN かを BE と同じ権限名で判定する。
     */
    private void verifyReceiptManageContract(String body) throws Exception {
        String marker = "item.access === '" + RECEIPT_MANAGE_ACCESS + "'";
        int branch = body.indexOf(marker);
        assertThat(branch).as("領収書の access 分岐は機能ゲートの後").isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        assertThat(branch).as("領収書の access 分岐は SYSTEM_ADMIN の素通しより前")
                .isLessThan(body.indexOf("ctx.operatorBypass && !ctx.memberLensActive"));
        String block = body.substring(branch, body.indexOf("\n  }", branch)).replaceAll("\\s+", " ");
        assertThat(block).contains("if (ctx.memberLensActive) return false",
                "if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false",
                "resolveReceiptManage(", "isScopeAdmin: ctx.isScopeAdmin", "roleName: ctx.roleName",
                "ctx.can(RECEIPT_MANAGE_PERMISSION)");
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String access = Files.readString(root.resolve("frontend/app/utils/receiptAccess.ts"));
        assertThat(access).as("FE の権限名は BE の ReceiptManageAccessGuard.RECEIPT_MANAGE と一致する")
                .contains("export const RECEIPT_MANAGE_PERMISSION = '"
                        + com.mannschaft.app.receipt.service.ReceiptManageAccessGuard.RECEIPT_MANAGE + "'");
        assertThat(access.replaceAll("\\s+", " ")).contains("return input.isScopeAdmin",
                "(input.roleName === 'DEPUTY_ADMIN' && input.permissions.includes(RECEIPT_MANAGE_PERMISSION))");
    }

    private void verifyModuleVisibility(String source) {
        assertThat(source.replaceAll("\\s+", " ")).contains(
                "if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false");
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
        return parseItems(name, scope, source, Files.readString(root.resolve(SHARED_ADMIN_MENU_SOURCE)));
    }

    private static final Pattern ADMIN_EXPANSION = Pattern.compile("\\.\\.\\.adminItems\\('([^']+)'\\),");
    private static final Pattern ADMIN_PAGE_ITEM = Pattern.compile(
            "adminPageItem\\(\\s*'([^']+)',\\s*'[^']+',\\s*(?:sidebarKey\\('[^']+'\\)|'[^']+'),\\s*'[^']+',\\s*page\\('([^']+)'\\),\\s*(null|'[^']*'),\\s*'([A-Z_]+)'(?:,\\s*'([^']+)')?\\s*\\)");
    private static final Pattern SETTINGS_ITEM = Pattern.compile(
            "settingsItem\\(\\s*'([^']+)',\\s*'[^']+',\\s*'[^']+',\\s*'[^']+',\\s*(?:'([A-Z_]+)'|isTeam \\? '([A-Z_]+)' : '([A-Z_]+)')\\s*\\)");

    /** 行頭から呼び出し位置までのスコープ条件（{@code if (isTeam)} / {@code if (!isTeam)}）。 */
    private static final Pattern TEAM_ONLY_GUARD = Pattern.compile("if \\(isTeam\\)\\s*(?:items\\.push\\()?$");
    private static final Pattern ORG_ONLY_GUARD = Pattern.compile("if \\(!isTeam\\)\\s*(?:items\\.push\\()?$");

    /** 呼び出しの行内で解釈できる前置き（無条件 / 同じ行の if (isTeam)・if (!isTeam) / items.push( の組合せ）。 */
    private static final Pattern CALL_PREFIX = Pattern.compile("^(?:if \\(!?isTeam\\) )?(?:items\\.push\\()?$");
    private static final Pattern ROLE_TERNARY = Pattern.compile("isTeam \\? '[A-Z_]+' : '[A-Z_]+'");
    private static final Pattern SCOPE_CONSTRUCT = Pattern.compile("\\bif\\s*\\(|\\belse\\b|\\bswitch\\b|\\bcase\\b|\\bisTeam\\b|\\bscopeType\\b|\\bwhile\\b|\\bfor\\s*\\(");
    private static final Pattern KNOWN_NON_CALL_LINE = Pattern.compile(
            "^(?:const isTeam = scope\\.scopeType === 'team'|const sidebarKey = \\(name: string\\) => \\(isTeam \\? `teamSidebar\\.item\\.\\$\\{name\\}` : `orgSidebar\\.\\$\\{name\\}`\\)"
                    + "|if \\(isValidNumericId\\(scope\\.numericScopeId\\)\\) \\{|const query = buildAdminScopeQuery\\(scope\\.scopeType, scope\\.numericScopeId\\))$");

    /**
     * 項目生成部（getScopeAdminMenuItems 本体）にスコープ条件として解釈できない構文があれば失敗させる（fail-closed）。
     * 解釈できるのは Javadoc に挙げた形式だけで、それ以外（改行・ブロック・else・三項・&&・他の if など）は黙って通さない。
     */
    private static void assertOnlyUnderstoodScopeConditions(String shared) {
        int start = shared.indexOf("export function getScopeAdminMenuItems(");
        boolean hasCalls = Pattern.compile("(?:adminPageItem|settingsItem)\\(\\s*'").matcher(shared).find();
        if (start < 0) {
            assertThat(hasCalls).as("項目生成関数 getScopeAdminMenuItems が見つからない").isFalse();
            return;
        }
        int end = shared.indexOf("\n}\n", start);
        String body = shared.substring(start, end < 0 ? shared.length() : end);
        String[] lines = body.split("\n", -1);
        int bodyStart = 0;
        while (bodyStart < lines.length && !lines[bodyStart].trim().startsWith("): ScopeAdminMenuItem[] {")) bodyStart++;
        for (int i = bodyStart + 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.equals("]") || line.equals("],") || line.equals("return items") || line.equals("}")
                    || line.equals("const items: ScopeAdminMenuItem[] = []")
                    || line.startsWith("const adminPages: ScopeAdminMenuItem[] = [")
                    || line.startsWith("const page = (path: string) => ")
                    || line.startsWith("items.push(...adminPages.filter(")) continue;
            Matcher call = Pattern.compile("(?:adminPageItem|settingsItem)\\(").matcher(line);
            if (call.find()) {
                String prefix = line.substring(0, call.start()).trim();
                String rest = ROLE_TERNARY.matcher(line.substring(call.start())).replaceAll("");
                assertThat(CALL_PREFIX.matcher(prefix).matches() && !SCOPE_CONSTRUCT.matcher(rest).find())
                        .as("共通定義に未認識のスコープ条件がある（解釈できるのは無条件・同じ行の if (isTeam)/if (!isTeam)・ロール三項のみ）: %s", line).isTrue();
            } else if (!KNOWN_NON_CALL_LINE.matcher(line).matches()) {
                assertThat(SCOPE_CONSTRUCT.matcher(line).find() || line.contains("&&") || line.endsWith("{") || line.endsWith("("))
                        .as("共通定義に未認識のスコープ条件がある: %s", line).isFalse();
            }
        }
    }

    /** 文字列リテラル（' " `）の外にある // と /* *​/ のコメントを除去する（改行は保つ）。 */
    static String stripComments(String src) {
        StringBuilder out = new StringBuilder();
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                int j = i + 1;
                while (j < n && src.charAt(j) != c) j += src.charAt(j) == '\\' ? 2 : 1;
                int end = Math.min(j + 1, n);
                out.append(src, i, end);
                i = end;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                int close = src.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                for (int k = i; k < end; k++) if (src.charAt(k) == '\n') out.append('\n');
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * 共通定義（useScopeAdminMenuItems.ts）の項目を「スコープ → キー → 項目」で取り出す。コメントは除外する。
     * {@code if (isTeam)} / {@code if (!isTeam)} 付きの settingsItem はそのスコープだけ、{@code isTeam ? 'A' : 'B'} の
     * ロールはスコープごとの値、/admin/* の項目は両スコープに登録する。呼び出し箇所を一つでも解釈できなければ失敗する。
     */
    private Map<String, Map<String, Item>> parseSharedAdminItems(String sharedWithComments) {
        String shared = stripComments(sharedWithComments);
        assertOnlyUnderstoodScopeConditions(shared);
        Map<String, Map<String, Item>> byScope = new HashMap<>();
        byScope.put("TEAM", new HashMap<>());
        byScope.put("ORGANIZATION", new HashMap<>());
        Matcher pages = ADMIN_PAGE_ITEM.matcher(shared);
        int parsed = 0;
        while (pages.find()) {
            String module = pages.group(3).equals("null") ? null : pages.group(3).replace("'", "");
            Item item = new Item(pages.group(1), pages.group(2), module, pages.group(4), pages.group(5));
            byScope.get("TEAM").put(item.label(), item);
            byScope.get("ORGANIZATION").put(item.label(), item);
            parsed++;
        }
        Matcher settings = SETTINGS_ITEM.matcher(shared);
        while (settings.find()) {
            int lineStart = shared.lastIndexOf('\n', settings.start()) + 1;
            String before = shared.substring(lineStart, settings.start()).trim();
            boolean teamOnly = TEAM_ONLY_GUARD.matcher(before).find();
            boolean orgOnly = ORG_ONLY_GUARD.matcher(before).find();
            String key = settings.group(1);
            String teamRole = settings.group(2) != null ? settings.group(2) : settings.group(3);
            String orgRole = settings.group(2) != null ? settings.group(2) : settings.group(4);
            // settings/* はスコープ相対・モジュールなし。
            if (!orgOnly) byScope.get("TEAM").put(key, new Item(key, "settings/" + key, null, teamRole, null));
            if (!teamOnly) byScope.get("ORGANIZATION").put(key, new Item(key, "settings/" + key, null, orgRole, null));
            parsed++;
        }
        long calls = Pattern.compile("(?:adminPageItem|settingsItem)\\(\\s*'").matcher(shared).results().count();
        assertThat(parsed).as("共通定義の項目呼び出しをすべて解釈する").isEqualTo((int) calls);
        return byScope;
    }

    private List<Item> parseItems(String name, String source) {
        return parseItems(name, source, "");
    }

    private List<Item> parseItems(String name, String source, String shared) {
        return parseItems(name, "TEAM", source, shared);
    }

    private List<Item> parseItems(String name, String scope, String source, String shared) {
        Map<String, Item> sharedItems = parseSharedAdminItems(shared).get(scope);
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
                Matcher expansion = ADMIN_EXPANSION.matcher(line);
                if (expansion.matches()) {
                    // 共通定義へ展開される項目（adminItems）。解決できなければ未認識として失敗させる。
                    Item resolved = sharedItems.get(expansion.group(1));
                    assertThat(resolved).as(name + "（" + scope + "）の未認識の展開（共通定義がこのスコープで生成しないキーを含む）: " + line).isNotNull();
                    items.add(resolved);
                    declared++;
                    continue;
                }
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
