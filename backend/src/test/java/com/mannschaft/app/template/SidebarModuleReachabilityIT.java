package com.mannschaft.app.template;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.template.repository.*;
import com.mannschaft.app.template.service.ModuleService;
import org.junit.jupiter.api.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * 展開 {@code ...adminItems('<key>'),}（CMP-260902-1016）を扱う。展開は共通定義 {@code useScopeAdminMenuItems.ts} の
 * {@code getScopeAdminMenuItems} を<strong>実際に実行した結果</strong>のスナップショット
 * {@code frontend/tests/unit/guards/scope-admin-menu-items.json}（スコープ → 展開キー → path・moduleSlug・requiredRole・access）
 * で解決し、同じ検査にかける。TS ソースを正規表現で読む方式は書式の変化（改行・ブロック・filter 内の条件・CRLF 等）で
 * 空振りしたためやめた。スナップショットと共通定義の一致は FE の番人
 * {@code frontend/tests/unit/guards/scope-admin-menu-items-snapshot.spec.ts} が検査する（不一致は再生成コマンドを示して赤）。</p>
 *
 * <p>fail-closed: スナップショットが読めない・空・形式不正（TEAM / ORGANIZATION 以外のスコープ、空のスコープ、
 * 属性の欠落・余剰・型違い）は赤。そのスコープのスナップショットに無いキーの展開は「未認識の展開」として赤。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SidebarModuleReachabilityIT extends AbstractFlywaySchemaIntegrationTest {
    @Autowired DataSource dataSource;
    @Autowired ModuleService service;
    @Autowired TeamEnabledModuleRepository teamEnabledModules;
    @Autowired OrganizationEnabledModuleRepository organizationEnabledModules;
    private static final long EMPTY_SCOPE_ID = Long.MAX_VALUE;
    /** 求人管理はチーム ADMIN・jobs.manage を持つ DEPUTY_ADMIN だけ（CMP-261127-1120）。 */
    private static final String JOBS_MANAGE_ACCESS = "jobs-manage";
    private static final String JOBS_MANAGE_BRANCH =
            "if (item.access === 'jobs-manage') return ctx.scopeType === 'team' && !ctx.memberLensActive && (ctx.isScopeAdmin || (ctx.roleName === 'DEPUTY_ADMIN' && ctx.can('jobs.manage')))";
    /** 領収書の管理（CMP-261208-1107）の access 種別。 */
    private static final String RECEIPT_MANAGE_ACCESS = "receipt-manage";
    /**
     * スコープの ADMIN・DEPUTY_ADMIN 割当（BE の EffectivePermissionsResponse#scopeAdminOrDeputy）の access 種別
     * （CMP-261211-1354。組織メニューの権限グループ）。
     */
    private static final String SCOPE_ADMIN_OR_DEPUTY_ACCESS = "scope-admin-or-deputy";
    /**
     * 共有の表示判定（useSidebarItemVisibility）の scope-admin-or-deputy 分岐（メンバーレンズ中は出さず、BE の scopeAdminOrDeputy
     * 由来の canManageScope で判定）。BaseSidebar は useRoleAccess.canManageScope を ctx.canManageScope として渡す。
     */
    private static final String SCOPE_ADMIN_OR_DEPUTY_BRANCH =
            "if (item.access === '" + SCOPE_ADMIN_OR_DEPUTY_ACCESS + "') return !ctx.memberLensActive && ctx.canManageScope";
    /**
     * クイック確認（確認通知の管理）の access 種別（CMP-261020-1531 PR-A2）。資格は BE の
     * {@code EffectivePermissionsResponse#canManageConfirmable}（hasAdminOrPermissionInScope(…, SEND_NOTIFICATION)）。
     */
    private static final String CONFIRMABLE_MANAGE_ACCESS = "confirmable-manage";
    /**
     * 共有の表示判定の confirmable-manage 分岐（メンバーレンズ中は出さず、BE の canManageConfirmable 由来の
     * ctx.canManageConfirmable で判定。ロール段や permissions から組み立て直さない）。
     */
    private static final String CONFIRMABLE_MANAGE_BRANCH =
            "if (item.access === '" + CONFIRMABLE_MANAGE_ACCESS + "') return !ctx.memberLensActive && ctx.canManageConfirmable";
    /** チーム・組織のクイック確認の項目（labelKey）。 */
    private static final Map<String, String> CONFIRMABLE_LABELS = Map.of(
            "TEAM", "teamSidebar.item.confirmableNotifications",
            "ORGANIZATION", "orgSidebar.confirmableNotifications");
    /**
     * 表示判定のロールの許可リスト（CMP-261020-1531 PR-A1 §3.3）。機能ゲート・閉鎖の判定の直後、access の分岐より前で、
     * roleName が MEMBER・DEPUTY_ADMIN・ADMIN でなければ false を返す（未知のロール・null・SYSTEM_ADMIN・GUEST）。
     * SUPPORTER は supporterAccess の付いた項目（安否確認）だけの例外（CMP-261226-0029）。
     * 除外方式（SUPPORTER・GUEST を名指しで除く）は未知のロールを通すのでやめる。
     */
    private static final String SCOPE_MEMBER_ROLES_DECLARATION =
            "const SCOPE_MEMBER_ROLES: readonly string[] = ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER']";
    private static final String SCOPE_SIDEBAR_ROLES_DECLARATION =
            "const SCOPE_SIDEBAR_ROLES: readonly string[] = [...SCOPE_MEMBER_ROLES, 'SUPPORTER']";
    /** 項目ごとの許可リスト。supporterAccess の付いた項目だけ SUPPORTER を含むリストを使う（CMP-261226-0029）。 */
    private static final String ALLOWED_ROLES_SELECTION =
            "const allowedRoles = item.supporterAccess === true ? SCOPE_SIDEBAR_ROLES : SCOPE_MEMBER_ROLES";
    private static final String ALLOW_LIST_BRANCH =
            "if (ctx.roleName === null || !allowedRoles.includes(ctx.roleName)) return false";
    /** サポーターにも出す項目（labelKey）。安否確認だけ（CMP-261226-0029 の御裁可）。 */
    private static final Map<String, String> SUPPORTER_LABELS = Map.of(
            "TEAM", "teamSidebar.item.safety_check",
            "ORGANIZATION", "orgSidebar.safety");
    /**
     * モジュール判定（CMP-261020-1531 PR-A1 §3.2）。access の分岐より前に置く（掲示板カテゴリの content-manage など、
     * モジュールを持つ access 項目でもモジュール無効なら出さない）。
     */
    private static final String MODULE_BRANCH =
            "if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false";
    /** 表示判定の関数直下（字下げ2つ）に置いた共通モジュール判定の行。分岐の中の判定は含めない。 */
    private static final String TOP_LEVEL_MODULE_LINE = "\n  " + MODULE_BRANCH + "\n";
    /** 管理系項目の共通定義の実行結果（TeamSidebar / OrganizationSidebar が adminItems で展開する。FE の番人が生成・ドリフト検査する）。 */
    private static final String SHARED_ADMIN_MENU_SNAPSHOT = "frontend/tests/unit/guards/scope-admin-menu-items.json";
    private static final ObjectMapper JSON = new ObjectMapper();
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
            // CMP-261020-1531 AC-04: 掲示板カテゴリは content-manage（ADMIN／MANAGE_CONTENT の DEPUTY_ADMIN）で、bulletin モジュールを持つ。
            // モジュールを持つ access 項目も、下の到達性検査（problems）でモジュールの有効化可否まで検査する。
            assertThat(items).as(scope + " の掲示板カテゴリ（content-manage・bulletin）")
                    .anyMatch(i -> "bulletin-categories".equals(i.label()) && "content-manage".equals(i.access()) && "bulletin".equals(i.module()));
            // CMP-261020-1531 AC-05（PR-A2）: クイック確認は confirmable-manage（BE の判定値 canManageConfirmable）で、モジュールを持たない。
            assertThat(items).as(scope + " のクイック確認（confirmable-manage）")
                    .anyMatch(i -> CONFIRMABLE_LABELS.get(scope).equals(i.label()) && CONFIRMABLE_MANAGE_ACCESS.equals(i.access()) && i.module() == null);
            // CMP-261226-0029: サポーターにも出す項目は安否確認だけ
            assertThat(supporterLabels(scope)).as(scope + " の supporterAccess の項目").containsExactly(SUPPORTER_LABELS.get(scope));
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
        // メニューを出さない人だけを取得前に抜ける門を反転すると検出されること
        String guardInverted = base.replace("if (!canOpen.value) {\n      loadState.value = 'loaded'",
                "if (canOpen.value) {\n      loadState.value = 'loaded'");
        assertThat(guardInverted).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyModuleLoading(guardInverted)).isInstanceOf(AssertionError.class);
        verifyBaseSidebarDelegation(base);
        // CMP-261020-1531 PR-A1: 運営の素通し入力（operatorBypass）は撤去した。BaseSidebar に差し込み直すと検出されること
        String bypassRestored = base.replace("enabledModuleSlugs: enabledSlugs.value,",
                "enabledModuleSlugs: enabledSlugs.value,\n    operatorBypass: roleName.value === 'SYSTEM_ADMIN' && !props.memberLensActive,");
        assertThat(bypassRestored).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyBaseSidebarDelegation(bypassRestored)).isInstanceOf(AssertionError.class);
        String visibility = Files.readString(root.resolve(VISIBILITY_SOURCE));
        // 表示判定に SA の素通し分岐（入力でも roleName の名指しでも）を差し込むと検出されること
        String bypassBranchRestored = visibility.replace("  " + ALLOW_LIST_BRANCH, "  if (ctx.operatorBypass && !ctx.memberLensActive) return true\n  " + ALLOW_LIST_BRANCH);
        assertThat(bypassBranchRestored).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(bypassBranchRestored)).isInstanceOf(AssertionError.class);
        String sysadminBranch = visibility.replace("  " + ALLOW_LIST_BRANCH, "  if (ctx.roleName === 'SYSTEM_ADMIN') return true\n  " + ALLOW_LIST_BRANCH);
        assertThat(sysadminBranch).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(sysadminBranch)).isInstanceOf(AssertionError.class);
        // 許可リストを access の分岐より後ろへ動かす・除外方式へ戻すと検出されること
        String allowListMoved = visibility.replace("  " + ALLOW_LIST_BRANCH + "\n", "")
                .replace("  if (ctx.memberLensActive) {", "  " + ALLOW_LIST_BRANCH + "\n  if (ctx.memberLensActive) {");
        assertThat(allowListMoved).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(allowListMoved)).isInstanceOf(AssertionError.class);
        String exclusion = visibility.replace(ALLOW_LIST_BRANCH,
                "if (ctx.roleName === null || ctx.roleName === 'SUPPORTER' || ctx.roleName === 'GUEST') return false");
        assertThat(exclusion).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(exclusion)).isInstanceOf(AssertionError.class);
        // サポーターの例外を全項目へ広げる・許可リストに別のロールを足すと検出されること（CMP-261226-0029）
        for (String widened : List.of(
                visibility.replace(ALLOWED_ROLES_SELECTION, "const allowedRoles = SCOPE_SIDEBAR_ROLES"),
                visibility.replace("[...SCOPE_MEMBER_ROLES, 'SUPPORTER']", "[...SCOPE_MEMBER_ROLES, 'SUPPORTER', 'GUEST']"))) {
            assertThat(widened).isNotEqualTo(visibility);
            assertThatThrownBy(() -> verifyVisibilityOrder(widened)).isInstanceOf(AssertionError.class);
        }
        // モジュール判定を access の分岐より後ろへ動かすと検出されること（掲示板カテゴリにモジュール判定が効かなくなる）
        String moduleMoved = visibility.replaceFirst(Pattern.quote("  " + MODULE_BRANCH + "\n"), "")
                .replace("  if (ctx.memberLensActive) {", "  " + MODULE_BRANCH + "\n  if (ctx.memberLensActive) {");
        assertThat(moduleMoved).isNotEqualTo(visibility);
        assertThatThrownBy(() -> verifyVisibilityOrder(moduleMoved)).isInstanceOf(AssertionError.class);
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
        String shared = Files.readString(root.resolve(SHARED_ADMIN_MENU_SNAPSHOT));
        assertThat(problems("TEAM", parseItems("fixture", mutated, shared), definitions, teamDefaults))
                .anyMatch(message -> message.contains("chat") && message.contains("unknown_guard_slug"));
        // 展開の解決不能（共通定義に無いキー）は未認識として失敗する
        String unknownKey = source.replaceFirst("\\.\\.\\.adminItems\\('receipts'\\)", "...adminItems('no-such-key')");
        assertThat(unknownKey).isNotEqualTo(source);
        assertThatThrownBy(() -> parseItems("fixture", unknownKey, shared)).isInstanceOf(AssertionError.class);
        // (a) 組織側にチーム限定キー（shift）を展開すると、共通定義がそのスコープで生成しないため失敗する
        String orgSource = Files.readString(root.resolve("frontend/app/components/OrganizationSidebar.vue"));
        assertThatCode(() -> parseItems("fixture", "ORGANIZATION", orgSource, shared)).doesNotThrowAnyException();
        String orgWithTeamOnly = orgSource.replaceFirst("(\\.\\.\\.adminItems\\('[^']+'\\),)", "$1\n      ...adminItems('shift'),");
        assertThat(orgWithTeamOnly).isNotEqualTo(orgSource);
        assertThatThrownBy(() -> parseItems("fixture", "ORGANIZATION", orgWithTeamOnly, shared)).isInstanceOf(AssertionError.class);
        // (b) 展開経由の項目（スナップショット側）のモジュール指定を未知値へ差し替えると検出する
        ObjectNode unknownModule = (ObjectNode) JSON.readTree(shared);
        ((ObjectNode) unknownModule.get("TEAM").get("receipts")).put("moduleSlug", "unknown_guard_slug");
        assertThat(problems("TEAM", parseItems("fixture", source, JSON.writeValueAsString(unknownModule)), definitions, teamDefaults))
                .anyMatch(message -> message.contains("receipts") && message.contains("unknown_guard_slug"));
        // (b2) CMP-261020-1531: モジュールを持つ content-manage 項目（掲示板カテゴリ）のモジュール指定を未知値へ差し替えると検出する
        //      （access 項目でも到達性検査を飛ばさない）
        ObjectNode unknownBulletinModule = (ObjectNode) JSON.readTree(shared);
        ((ObjectNode) unknownBulletinModule.get("TEAM").get("bulletin-categories")).put("moduleSlug", "unknown_guard_slug");
        assertThat(problems("TEAM", parseItems("fixture", source, JSON.writeValueAsString(unknownBulletinModule)), definitions, teamDefaults))
                .anyMatch(message -> message.contains("bulletin-categories") && message.contains("unknown_guard_slug"));
        // (c) スナップショットから項目を消すと展開が解決できず失敗する
        ObjectNode removed = (ObjectNode) JSON.readTree(shared);
        assertThat(((ObjectNode) removed.get("TEAM")).remove("receipts")).isNotNull();
        assertThatThrownBy(() -> parseItems("fixture", source, JSON.writeValueAsString(removed))).isInstanceOf(AssertionError.class);
        // 属性の欠落・余剰・型違いも形式不正として失敗する
        ObjectNode missingRole = (ObjectNode) JSON.readTree(shared);
        ((ObjectNode) missingRole.get("TEAM").get("receipts")).remove("requiredRole");
        assertThatThrownBy(() -> parseSharedAdminItems(JSON.writeValueAsString(missingRole))).isInstanceOf(AssertionError.class);
        ObjectNode extraField = (ObjectNode) JSON.readTree(shared);
        ((ObjectNode) extraField.get("TEAM").get("receipts")).put("unexpected", "x");
        assertThatThrownBy(() -> parseSharedAdminItems(JSON.writeValueAsString(extraField))).isInstanceOf(AssertionError.class);
        ObjectNode wrongType = (ObjectNode) JSON.readTree(shared);
        ((ObjectNode) wrongType.get("TEAM").get("receipts")).put("moduleSlug", 1);
        assertThatThrownBy(() -> parseSharedAdminItems(JSON.writeValueAsString(wrongType))).isInstanceOf(AssertionError.class);
        ObjectNode emptyScope = (ObjectNode) JSON.readTree(shared);
        emptyScope.set("ORGANIZATION", JSON.createObjectNode());
        assertThatThrownBy(() -> parseSharedAdminItems(JSON.writeValueAsString(emptyScope))).isInstanceOf(AssertionError.class);
        // (d) スナップショットが空・空オブジェクト・壊れた JSON・配列なら失敗する（fail-closed）
        for (String broken : List.of("", "  \n", "{}", "{\"TEAM\":", "[]", "null")) {
            assertThatThrownBy(() -> parseItems("fixture", source, broken)).as("壊れたスナップショット: [%s]", broken).isInstanceOf(AssertionError.class);
        }
        // CMP-261211-1354: scope-admin-or-deputy の契約は、メンバーレンズの除外・判定式のすり替え・許可リストより前への移動・
        // BaseSidebar の入力の差し替えを検出する（CMP-261020-1531 PR-A1: 素通し分岐の撤去に伴い、移動先を許可リストの前に改めた）
        String visible = visibilityBody(visibility);
        verifyScopeAdminOrDeputyContract(visible, base);
        String noLens = visible.replace("return !ctx.memberLensActive && ctx.canManageScope", "return ctx.canManageScope");
        assertThat(noLens).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyScopeAdminOrDeputyContract(noLens, base)).isInstanceOf(AssertionError.class);
        String swapped = visible.replace("!ctx.memberLensActive && ctx.canManageScope", "!ctx.memberLensActive && ctx.isAdminOrDeputy");
        assertThat(swapped).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyScopeAdminOrDeputyContract(swapped, base)).isInstanceOf(AssertionError.class);
        String moved = visible.replace("  " + SCOPE_ADMIN_OR_DEPUTY_BRANCH + "\n", "")
                .replace("  " + ALLOW_LIST_BRANCH, "  " + SCOPE_ADMIN_OR_DEPUTY_BRANCH + "\n  " + ALLOW_LIST_BRANCH);
        assertThat(moved).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyScopeAdminOrDeputyContract(moved, base)).isInstanceOf(AssertionError.class);
        String inputSwapped = base.replace("canManageScope: canManageScope.value", "canManageScope: isAdminOrDeputy.value");
        assertThat(inputSwapped).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyScopeAdminOrDeputyContract(visible, inputSwapped)).isInstanceOf(AssertionError.class);
        // CMP-261226-0545: モジュール判定の削除・反転・return の後ろへの移動・別の access への限定を検出する
        // （CMP-261020-1531 で判定は access の分岐より前の共通判定になったので、その行を変異させる）
        String withoutModule = visible.replace(TOP_LEVEL_MODULE_LINE, "\n");
        assertThat(withoutModule).isNotEqualTo(visible);
        for (String moduleMutated : List.of(
                withoutModule,
                visible.replace(TOP_LEVEL_MODULE_LINE,
                        TOP_LEVEL_MODULE_LINE.replace("!ctx.enabledModuleSlugs.has", "ctx.enabledModuleSlugs.has")),
                withoutModule.replace("  " + SCOPE_ADMIN_OR_DEPUTY_BRANCH + "\n",
                        "  " + SCOPE_ADMIN_OR_DEPUTY_BRANCH + "\n  " + MODULE_BRANCH + "\n"),
                visible.replace(TOP_LEVEL_MODULE_LINE,
                        TOP_LEVEL_MODULE_LINE.replace("if (item.moduleSlug", "if (item.access === 'scope-admin' && item.moduleSlug")))) {
            assertThat(moduleMutated).isNotEqualTo(visible);
            assertThatThrownBy(() -> verifyScopeAdminOrDeputyContract(moduleMutated, base)).as("モジュール判定の変異: %s", moduleMutated)
                    .isInstanceOf(AssertionError.class);
        }
        // 住民台帳（組織メニュー）のモジュール指定を未知値へ差し替えると、access を持つ項目でも到達性の検査が検出する
        String unknownResidentModule = orgSource.replace("moduleSlug: 'resident_register'", "moduleSlug: 'unknown_guard_slug'");
        assertThat(unknownResidentModule).isNotEqualTo(orgSource);
        assertThat(problems("ORGANIZATION", parseItems("fixture", "ORGANIZATION", unknownResidentModule, shared), definitions, orgDefaults))
                .anyMatch(message -> message.contains("orgSidebar.residents") && message.contains("unknown_guard_slug"));
        // CMP-261020-1531 PR-A2: confirmable-manage の契約は、メンバーレンズの除外・判定式のすり替え（ロール段・permissions での代用）・
        // 許可リストより前への移動・BaseSidebar の入力の差し替えを検出する
        verifyConfirmableManageContract(visible, base);
        String confirmableNoLens = visible.replace("return !ctx.memberLensActive && ctx.canManageConfirmable", "return ctx.canManageConfirmable");
        assertThat(confirmableNoLens).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyConfirmableManageContract(confirmableNoLens, base)).isInstanceOf(AssertionError.class);
        String confirmableSwapped = visible.replace("!ctx.memberLensActive && ctx.canManageConfirmable",
                "!ctx.memberLensActive && (ctx.isScopeAdmin || ctx.can('SEND_NOTIFICATION'))");
        assertThat(confirmableSwapped).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyConfirmableManageContract(confirmableSwapped, base)).isInstanceOf(AssertionError.class);
        String confirmableMoved = visible.replace("  " + CONFIRMABLE_MANAGE_BRANCH + "\n", "")
                .replace("  " + ALLOW_LIST_BRANCH, "  " + CONFIRMABLE_MANAGE_BRANCH + "\n  " + ALLOW_LIST_BRANCH);
        assertThat(confirmableMoved).isNotEqualTo(visible);
        assertThatThrownBy(() -> verifyConfirmableManageContract(confirmableMoved, base)).isInstanceOf(AssertionError.class);
        String confirmableInputSwapped = base.replace("canManageConfirmable: canManageConfirmable.value", "canManageConfirmable: isAdminOrDeputy.value");
        assertThat(confirmableInputSwapped).isNotEqualTo(base);
        assertThatThrownBy(() -> verifyConfirmableManageContract(visible, confirmableInputSwapped)).isInstanceOf(AssertionError.class);
    }

    @Test void mutationsAndControls() throws Exception {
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
        // 求人管理はチーム限定。モジュール・通常ロールの検査も継続する。
        assertThat(problems("TEAM", List.of(new Item("jobs", "jobs/manage", null, "DEPUTY_ADMIN", JOBS_MANAGE_ACCESS)), defs, Map.of())).isEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("jobs", "jobs/manage", null, "DEPUTY_ADMIN", JOBS_MANAGE_ACCESS)), defs, Map.of())).isNotEmpty();
        assertThat(problems("TEAM", List.of(new Item("jobs", "jobs/manage", "optional", "DEPUTY_ADMIN", JOBS_MANAGE_ACCESS)), defs, Map.of())).isNotEmpty();
        assertThat(problems("TEAM", List.of(new Item("jobs", "jobs/manage", null, "SYSTEM_ADMIN", JOBS_MANAGE_ACCESS)), defs, Map.of())).isNotEmpty();
        // CMP-261207-0833: ブログ設定の content-manage（ADMIN／MANAGE_CONTENT 付き DEPUTY_ADMIN）は両スコープで成立する。
        assertThat(problems("TEAM", List.of(new Item("blog settings", "x", null, "DEPUTY_ADMIN", "content-manage")), defs, Map.of())).isEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("blog settings", "x", null, "DEPUTY_ADMIN", "content-manage")), defs, Map.of())).isEmpty();
        // CMP-261020-1531 PR-A1: モジュール判定は access の分岐より前に移る。モジュールを持つ access 項目も到達性を検査する
        // （旧: access で早期 return するため検査しない＝isEmpty）。
        assertThat(problems("TEAM", List.of(new Item("access precedence", "x", "optional", "ADMIN", "scope-admin")), defs, Map.of()))
                .anyMatch(x -> x.contains("access precedence") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("TEAM", List.of(new Item("access no module", "x", null, "ADMIN", "scope-admin")), defs, Map.of())).isEmpty();
        // 掲示板カテゴリ（content-manage・モジュールあり）: 有効化できないモジュール・有効でない DEFAULT・定義の無いモジュールを検出し、
        // 有効な DEFAULT なら通す（壊れたモジュールの自己検査）
        assertThat(problems("TEAM", List.of(new Item("bulletin categories", "x", "optional", "DEPUTY_ADMIN", "content-manage")), defs, Map.of()))
                .anyMatch(x -> x.contains("bulletin categories") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("TEAM", List.of(new Item("bulletin categories", "x", "default", "DEPUTY_ADMIN", "content-manage")), defs, Map.of()))
                .anyMatch(x -> x.contains("bulletin categories") && x.contains("サービス応答に有効な DEFAULT がない"));
        assertThat(problems("TEAM", List.of(new Item("bulletin categories", "x", "no_such_module", "DEPUTY_ADMIN", "content-manage")), defs, Map.of()))
                .anyMatch(x -> x.contains("bulletin categories") && x.contains("定義なし又は無効"));
        assertThat(problems("TEAM", List.of(new Item("bulletin categories", "x", "default", "DEPUTY_ADMIN", "content-manage")), defs, Map.of("default", true))).isEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("bulletin categories", "x", "optional", "DEPUTY_ADMIN", "content-manage")), defs, Map.of())).isEmpty();
        // CMP-261211-1354: scope-admin-or-deputy（組織の権限グループ）は両スコープで成立する
        assertThat(problems("ORGANIZATION", List.of(new Item("permission groups", "x", null, "DEPUTY_ADMIN", SCOPE_ADMIN_OR_DEPUTY_ACCESS)), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("permission groups", "x", null, "DEPUTY_ADMIN", SCOPE_ADMIN_OR_DEPUTY_ACCESS)), defs, Map.of())).isEmpty();
        // CMP-261226-0545: scope-admin-or-deputy はモジュール到達性を引き続き検証する（早期 return 扱いにしない）
        assertThat(problems("TEAM", List.of(new Item("residents", "x", "optional", "DEPUTY_ADMIN", SCOPE_ADMIN_OR_DEPUTY_ACCESS)), defs, Map.of()))
                .anyMatch(x -> x.contains("residents") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("ORGANIZATION", List.of(new Item("residents", "x", "optional", "DEPUTY_ADMIN", SCOPE_ADMIN_OR_DEPUTY_ACCESS)), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("residents", "x", null, "SYSTEM_ADMIN", SCOPE_ADMIN_OR_DEPUTY_ACCESS)), defs, Map.of())).isNotEmpty();
        // CMP-261020-1531 PR-A2: クイック確認の confirmable-manage は両スコープで成立する。モジュールを持たせた場合も到達性を検査する
        // （壊れたモジュールの自己検査）
        assertThat(problems("TEAM", List.of(new Item("quick confirm", "x", null, "DEPUTY_ADMIN", CONFIRMABLE_MANAGE_ACCESS)), defs, Map.of())).isEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("quick confirm", "x", null, "DEPUTY_ADMIN", CONFIRMABLE_MANAGE_ACCESS)), defs, Map.of())).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("quick confirm", "x", "optional", "DEPUTY_ADMIN", CONFIRMABLE_MANAGE_ACCESS)), defs, Map.of()))
                .anyMatch(x -> x.contains("quick confirm") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("TEAM", List.of(new Item("quick confirm", "x", "no_such_module", "DEPUTY_ADMIN", CONFIRMABLE_MANAGE_ACCESS)), defs, Map.of()))
                .anyMatch(x -> x.contains("quick confirm") && x.contains("定義なし又は無効"));
        assertThat(problems("TEAM", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isNotEmpty();
        assertThat(problems("ORGANIZATION", List.of(new Item("org only", "x", null, "MEMBER", "shift-budget-view")), defs, Map.of())).isEmpty();
        // 領収書の access はモジュール到達性を引き続き検証する（早期 return 扱いにしない）
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", "optional", "DEPUTY_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of()))
                .anyMatch(x -> x.contains("receipt") && x.contains("このスコープでは有効化不可"));
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", "default", "DEPUTY_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of("default", true))).isEmpty();
        assertThat(problems("TEAM", List.of(new Item("receipt", "x", null, "SYSTEM_ADMIN", RECEIPT_MANAGE_ACCESS)), defs, Map.of())).isNotEmpty();
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String shared = Files.readString(root.resolve(SHARED_ADMIN_MENU_SNAPSHOT));
        assertThatThrownBy(() -> parseItems("fixture", "items: [\n{ path: 'x', labelKey: 'x', moduleSlug: null, requiredRole: 'MEMBER' },\n]", shared))
                .isInstanceOf(AssertionError.class);
    }

    private List<String> problems(String scope, List<Item> items, Map<String, Definition> defs, Map<String, Boolean> enabled) {
        List<String> errors = new ArrayList<>();
        for (Item item : items) {
            String prefix = scope + " " + item.label() + " (" + item.path() + ") module=" + item.module() + ": ";
            if (JOBS_MANAGE_ACCESS.equals(item.access())) {
                if (!scope.equals("TEAM")) errors.add(prefix + "チーム限定の access");
                // モジュール有効・通常ロールの検査は共通の下段へ進める。
            } else if ("shift-budget-view".equals(item.access())) {
                if (!scope.equals("ORGANIZATION")) errors.add(prefix + "組織限定の access");
            } else if (RECEIPT_MANAGE_ACCESS.equals(item.access()) || SCOPE_ADMIN_OR_DEPUTY_ACCESS.equals(item.access())) {
                // 領収書（CMP-261208-1107）・scope-admin-or-deputy（CMP-261226-0545）: 表示判定はこれらの access でもモジュール有効判定を行うため、
                // 早期 return 扱いにせず、通常ロールとモジュール到達性を下で検証する。
            } else if (item.access() != null) {
                if (!Set.of("scope-admin", CONFIRMABLE_MANAGE_ACCESS, "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate").contains(item.access())) errors.add(prefix + "access が通常ロールで成立しない");
                // access の分岐は早期 return するが、モジュール判定はその前にある（CMP-261020-1531 PR-A1）。
                // モジュールを持つ access 項目（掲示板カテゴリの content-manage など）は、下でモジュールの到達性を検査する。
                if (item.module() == null) continue;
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
     * 組み立てて共通部品 isRouteAvailable で判定する（全項目がリンク）。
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
        // CMP-261020-1531 PR-A1: ロールの許可リストとモジュール判定を access の分岐より前に置き、運営の素通し入力の分岐は撤去する。
        List<String> orderedBranches = List.of("!ctx.isFeatureVisible(feature)",
                ROUTE_GATE_BRANCH,
                ALLOWED_ROLES_SELECTION,
                ALLOW_LIST_BRANCH,
                MODULE_BRANCH,
                "item.access === 'scope-admin'", "item.access === '" + SCOPE_ADMIN_OR_DEPUTY_ACCESS + "'",
                "item.access === '" + JOBS_MANAGE_ACCESS + "'",
                "item.access === 'shift-manage'",
                "item.access === 'content-manage'",
                "item.access === 'shift-hourly-rate'", "item.access === 'loyalty-operate'",
                "ctx.memberLensActive",
                "item.requiredRole === 'DEPUTY_ADMIN'", "item.requiredRole === 'ADMIN'");
        assertThat(body).as("運営の素通し入力（operatorBypass）を表示判定に置かない").doesNotContain("operatorBypass");
        assertThat(body).as("ロールは除外方式でなく許可リストで判定する（未知のロールを通さない）")
                .doesNotContain("=== 'SUPPORTER'").doesNotContain("!== 'SUPPORTER'")
                .doesNotContain("=== 'GUEST'").doesNotContain("!== 'GUEST'");
        assertThat(source.replaceAll("\\s+", " ")).as("許可リストの定義").contains(SCOPE_MEMBER_ROLES_DECLARATION, SCOPE_SIDEBAR_ROLES_DECLARATION);
        // 戦役 Z-A PR5: 表示判定に SYSTEM_ADMIN の素通し枝を置かない（運営アカウントも実ロールで判定し、
        // 所属が無ければ MEMBER 以上の項目は出さない。docs/security/03 §3.6）。素通し枝が戻れば
        // モジュール無効・ロール不足の項目にも導線が出るため、モデルの前提が崩れる。
        assertThat(body).as("表示判定に SYSTEM_ADMIN の素通し枝を置かない")
                .doesNotContain("=== 'SYSTEM_ADMIN'").doesNotContain("!== 'SYSTEM_ADMIN'");
        int position = 0;
        for (String branch : orderedBranches) {
            int next = body.indexOf(branch, position);
            assertThat(next).as("表示分岐の順序: " + branch).isGreaterThanOrEqualTo(position);
            position = next + branch.length();
        }
    }

    /**
     * BaseSidebar が共有判定へ委譲し、運営の素通しを入力しない（入力 operatorBypass は撤去。CMP-261020-1531 PR-A1）こと。
     * 戦役 Z-A PR5: 運営専用アカウントはテナントに所属しないため、サイドバーでも実ロールだけで判定する（docs/security/03 §3.6）。
     */
    private void verifyBaseSidebarDelegation(String base) {
        String compact = base.replaceAll("\\s+", " ");
        assertThat(compact).as("BaseSidebar に SYSTEM_ADMIN の分岐を置かない")
                .doesNotContain("=== 'SYSTEM_ADMIN'").doesNotContain("!== 'SYSTEM_ADMIN'");
        assertThat(compact).as("BaseSidebar は運営の素通し入力を持たない").doesNotContain("operatorBypass");
        assertThat(compact).contains("return isSidebarItemVisible(item, {",
                "isFeatureVisible: featureVisibility.isVisible",
                "linkTo: item => itemLinkTo(item)",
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
        assertThat(branches).contains("scope-admin", "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate", CONFIRMABLE_MANAGE_ACCESS, JOBS_MANAGE_ACCESS)
                .allMatch(branch -> Set.of("scope-admin", "shift-manage", "content-manage", "shift-hourly-rate", "loyalty-operate", "shift-budget-view",
                        RECEIPT_MANAGE_ACCESS, SCOPE_ADMIN_OR_DEPUTY_ACCESS, CONFIRMABLE_MANAGE_ACCESS, JOBS_MANAGE_ACCESS).contains(branch));
        verifyJobsManageContract(source);
        verifyConfirmableManageContract(body, base);
        if (branches.contains(RECEIPT_MANAGE_ACCESS)) verifyReceiptManageContract(body);
        if (branches.contains(SCOPE_ADMIN_OR_DEPUTY_ACCESS)) verifyScopeAdminOrDeputyContract(body, base);
        if (branches.contains("shift-budget-view")) {
            assertThat(body).contains("ctx.scopeType !== 'organization'", "ctx.can('BUDGET_VIEW')");
            assertThat(body.indexOf("item.access === 'shift-budget-view'")).isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        }
        verifyBaseSidebarDelegation(base);
        verifyModuleLoading(base);
        verifyModuleVisibility(source);
        // CMP-261020-1531 PR-A1: 入力 operatorBypass は型からも呼び出し側（設定ハブ）からも撤去する
        assertThat(source).as("useSidebarItemVisibility に operatorBypass を残さない").doesNotContain("operatorBypass");
        String hub = Files.readString(root.resolve("frontend/app/components/admin/AdminSettingsHub.vue"));
        assertThat(hub).as("AdminSettingsHub に operatorBypass を残さない").doesNotContain("operatorBypass");
    }

    /** 求人管理の判定式と、機能・所属・モジュールより後、ロール段より前の評価を固定する。 */
    private void verifyJobsManageContract(String source) {
        verifyVisibilityOrder(source);
        assertThat(visibilityBody(source)).contains(JOBS_MANAGE_BRANCH);
    }

    @Test void jobsManageContractMutationsAreDetected() throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String source = Files.readString(root.resolve(VISIBILITY_SOURCE));
        verifyJobsManageContract(source);
        for (String changed : List.of(
                JOBS_MANAGE_BRANCH.replace("ctx.scopeType === 'team' && ", ""),
                JOBS_MANAGE_BRANCH.replace("!ctx.memberLensActive && ", ""),
                JOBS_MANAGE_BRANCH.replace("ctx.can('jobs.manage')", "true"),
                JOBS_MANAGE_BRANCH.replace("ctx.roleName === 'DEPUTY_ADMIN' && ", ""))) {
            String mutated = source.replace(JOBS_MANAGE_BRANCH, changed);
            assertThat(mutated).isNotEqualTo(source);
            assertThatThrownBy(() -> verifyJobsManageContract(mutated)).isInstanceOf(AssertionError.class);
        }
        String moved = source.replace("  " + JOBS_MANAGE_BRANCH + "\n", "")
                .replace("  " + ALLOW_LIST_BRANCH, "  " + JOBS_MANAGE_BRANCH + "\n  " + ALLOW_LIST_BRANCH);
        assertThat(moved).isNotEqualTo(source);
        assertThatThrownBy(() -> verifyJobsManageContract(moved)).isInstanceOf(AssertionError.class);
    }

    /**
     * 領収書の access（CMP-261208-1107）の契約: 機能ゲートの後・ロールの許可リストの後で判定し（許可リストに無いロールには出さない。
     * CMP-261020-1531 PR-A1 で素通し分岐・メンバー判定の位置の検査から置き換えた）、分岐内でメンバーレンズとモジュール有効を見て、
     * ADMIN か RECEIPT_MANAGE を持つ DEPUTY_ADMIN かを BE と同じ権限名で判定する。
     */
    private void verifyReceiptManageContract(String body) throws Exception {
        String marker = "item.access === '" + RECEIPT_MANAGE_ACCESS + "'";
        int branch = body.indexOf(marker);
        assertThat(branch).as("領収書の access 分岐は機能ゲートの後").isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        // 素通し入力の分岐は撤去済み（不在は verifyVisibilityOrder の doesNotContain で固定）。許可リストの後で判定する順序を固定する。
        int allowList = body.indexOf(ALLOW_LIST_BRANCH);
        assertThat(allowList).as("ロールの許可リストの分岐が存在する").isGreaterThanOrEqualTo(0);
        assertThat(branch).as("領収書の access 分岐は許可リストの後").isGreaterThan(allowList);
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

    /**
     * confirmable-manage の access（CMP-261020-1531 PR-A2）の契約: 機能ゲートの後・ロールの許可リストより後で、access 群の中
     * （ロール段の判定より前）で判定し、メンバーレンズ中は出さず、BE の canManageConfirmable と同じ判定（ctx.canManageConfirmable）を使う。
     * BaseSidebar は useRoleAccess.canManageConfirmable を ctx.canManageConfirmable に渡す。useRoleAccess は /me/permissions の
     * canManageConfirmable をそのまま使い（明示的な false を上書きしない）、値の無い旧 BE だけ isScopeAdmin と DEPUTY_ADMIN の
     * SEND_NOTIFICATION で代用する。
     */
    private void verifyConfirmableManageContract(String body, String base) throws Exception {
        int branch = body.indexOf(CONFIRMABLE_MANAGE_BRANCH);
        assertThat(branch).as("confirmable-manage の分岐は、メンバーレンズ中は出さず canManageConfirmable で判定する").isNotNegative();
        assertThat(branch).as("confirmable-manage の分岐は機能ゲートの後").isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        int allowList = body.indexOf(ALLOW_LIST_BRANCH);
        assertThat(allowList).as("ロールの許可リストの分岐が存在する").isNotNegative();
        assertThat(branch).as("confirmable-manage の分岐は許可リストの判定より後").isGreaterThan(allowList);
        int roleTier = body.indexOf("item.requiredRole === 'DEPUTY_ADMIN'");
        assertThat(roleTier).as("ロール段（requiredRole）の判定が存在する").isNotNegative();
        assertThat(branch).as("confirmable-manage の分岐は access 群の中（ロール段の判定より前）").isLessThan(roleTier);
        assertThat(base.replaceAll("\\s+", " ")).as("BaseSidebar は useRoleAccess.canManageConfirmable を渡す")
                .contains("canManageConfirmable: canManageConfirmable.value,");
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String roleAccess = Files.readString(root.resolve("frontend/app/composables/useRoleAccess.ts"));
        assertThat(roleAccess).as("useRoleAccess は /me/permissions の canManageConfirmable を読む").contains("canManageConfirmable");
        String sidebarType = Files.readString(root.resolve("frontend/app/types/sidebar.ts"));
        assertThat(sidebarType).as("SidebarItem.access の型に confirmable-manage がある").contains("'" + CONFIRMABLE_MANAGE_ACCESS + "'");
    }

    /**
     * scope-admin-or-deputy の access（CMP-261211-1354）の契約: 機能ゲートの後・ロールの許可リストより後で、access 群の中
     * （ロール段の判定より前）で判定し（CMP-261020-1531 PR-A1 で「素通し分岐より前」から置き換えた）、メンバーレンズ中は出さず、
     * moduleSlug を持つ項目は、その前の共通モジュール判定でモジュール有効を確かめる（CMP-261226-0545。住民台帳）。
     * BE の scopeAdminOrDeputy と同じ判定を使う。
     * BaseSidebar は useRoleAccess.canManageScope を ctx.canManageScope に渡し、FE の canManageScope は /me/permissions の
     * scopeAdminOrDeputy をそのまま使い、旧 BE だけ roleName の ADMIN／DEPUTY_ADMIN で代用する（SYSTEM_ADMIN の roleName では成立しない）。
     */
    private void verifyScopeAdminOrDeputyContract(String body, String base) throws Exception {
        int branch = body.indexOf(SCOPE_ADMIN_OR_DEPUTY_BRANCH);
        assertThat(branch).as("scope-admin-or-deputy の分岐は、メンバーレンズ中は出さず canManageScope で判定する").isNotNegative();
        int moduleBranch = body.indexOf(TOP_LEVEL_MODULE_LINE);
        assertThat(moduleBranch).as("moduleSlug を持つ項目のモジュール有効を、条件を付けずに確かめる").isNotNegative();
        assertThat(branch).as("モジュール判定は scope-admin-or-deputy の return より前").isGreaterThan(moduleBranch);
        assertThat(branch).as("scope-admin-or-deputy の分岐は機能ゲートの後").isGreaterThan(body.indexOf(ROUTE_GATE_BRANCH));
        int allowList = body.indexOf(ALLOW_LIST_BRANCH);
        assertThat(allowList).as("ロールの許可リストの分岐が存在する").isNotNegative();
        assertThat(branch).as("scope-admin-or-deputy の分岐は許可リストの判定より後").isGreaterThan(allowList);
        int roleTier = body.indexOf("item.requiredRole === 'DEPUTY_ADMIN'");
        assertThat(roleTier).as("ロール段（requiredRole）の判定が存在する").isNotNegative();
        assertThat(branch).as("scope-admin-or-deputy の分岐は access 群の中（ロール段の判定より前）").isLessThan(roleTier);
        assertThat(base.replaceAll("\\s+", " ")).as("BaseSidebar は useRoleAccess.canManageScope を渡す")
                .contains("canManageScope: canManageScope.value,");
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String roleAccess = Files.readString(root.resolve("frontend/app/composables/useRoleAccess.ts")).replaceAll("\\s+", " ");
        assertThat(roleAccess).as("canManageScope は BE の scopeAdminOrDeputy を使う").contains(
                "scopeAdminOrDeputyFromApi.value = response.data.scopeAdminOrDeputy ?? null",
                "const canManageScope = computed(() => scopeAdminOrDeputyFromApi.value ?? (roleName.value === 'ADMIN' || roleName.value === 'DEPUTY_ADMIN'), )");
        // BE の scopeAdminOrDeputy は応答 DTO の項目名と一致する（名前がずれると FE は旧 BE の代用判定に落ちる）
        assertThat(com.mannschaft.app.role.dto.EffectivePermissionsResponse.class.getDeclaredField("scopeAdminOrDeputy").getType())
                .isEqualTo(boolean.class);
    }

    private void verifyModuleVisibility(String source) {
        assertThat(source.replaceAll("\\s+", " ")).contains(
                "if (item.moduleSlug !== null && !ctx.enabledModuleSlugs.has(item.moduleSlug)) return false");
    }

    private void verifyModuleLoading(String source) {
        String compact = source.replaceAll("\\s+", " ");
        // メニューを出さない人（未所属・GUEST・所属の無い運営アカウント）は、モジュールを取らずに抜ける。
        // SUPPORTER は安否確認だけの例外で、モジュール有効状態で絞るために取得する（CMP-261226-0029）。
        // メンバーは実ロールどおりモジュール有効状態で絞る（戦役 Z-A PR5。旧 SYSTEM_ADMIN の取得省略は撤去）。
        assertThat(compact).contains("const canOpen = computed(() => canOpenScopeSidebar(roleName.value))",
                "if (!canOpen.value) { loadState.value = 'loaded' return }",
                "props.scopeType === 'organization' ? await getOrganizationModules(props.scopeId) : (await getTeamModules(props.scopeId)).data",
                "modules.filter(module => module.isEnabled).map(module => module.moduleSlug)");
    }

    private List<Item> readItems(String scope) throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String name = scope.equals("TEAM") ? "TeamSidebar.vue" : "OrganizationSidebar.vue";
        String source = Files.readString(root.resolve("frontend/app/components/" + name));
        return parseItems(name, scope, source, Files.readString(root.resolve(SHARED_ADMIN_MENU_SNAPSHOT)));
    }

    /** supporterAccess の付いた項目定義の labelKey（サイドバー本体の行。共通定義の管理項目は許可できない）。 */
    private List<String> supporterLabels(String scope) throws Exception {
        Path root = Files.exists(Path.of("../frontend")) ? Path.of("..") : Path.of(".");
        String name = scope.equals("TEAM") ? "TeamSidebar.vue" : "OrganizationSidebar.vue";
        String source = Files.readString(root.resolve("frontend/app/components/" + name));
        List<String> labels = new ArrayList<>();
        Matcher objects = Pattern.compile("\\{\\s*labelKey:[^\\n]*\\bsupporterAccess\\s*:[^\\n]*\\}").matcher(source);
        while (objects.find()) labels.add(field(objects.group(), "labelKey", false));
        return labels;
    }

    private static final Pattern ADMIN_EXPANSION = Pattern.compile("\\.\\.\\.adminItems\\('([^']+)'\\),");
    /** スナップショットの項目が持つ属性（過不足は形式不正）。 */
    private static final Set<String> SNAPSHOT_FIELDS = Set.of("labelKey", "path", "absolutePath", "moduleSlug", "requiredRole", "access");

    /**
     * 共通定義の実行結果スナップショット（scope-admin-menu-items.json）を「スコープ → 展開キー → 項目」で読む。
     * 読めない・空・形式不正は失敗させる（fail-closed）。項目の path は遷移先（absolutePath があればそれ、無ければスコープ相対の path）。
     */
    private Map<String, Map<String, Item>> parseSharedAdminItems(String snapshot) {
        JsonNode root;
        try {
            root = JSON.readTree(snapshot);
        } catch (Exception e) {
            throw new AssertionError("共通定義のスナップショットを JSON として読めない: " + SHARED_ADMIN_MENU_SNAPSHOT, e);
        }
        assertThat(root != null && root.isObject()).as("共通定義のスナップショットがオブジェクトでない（空・壊れている）").isTrue();
        Set<String> scopes = new HashSet<>();
        root.fieldNames().forEachRemaining(scopes::add);
        assertThat(scopes).as("スナップショットのスコープ").containsExactlyInAnyOrder("TEAM", "ORGANIZATION");
        Map<String, Map<String, Item>> byScope = new HashMap<>();
        for (String scope : scopes) {
            JsonNode entries = root.get(scope);
            assertThat(entries.isObject() && !entries.isEmpty()).as(scope + " の項目が空・オブジェクトでない").isTrue();
            Map<String, Item> items = new HashMap<>();
            entries.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode node = entry.getValue();
                String where = scope + " の " + key;
                assertThat(node.isObject()).as(where + " がオブジェクトでない").isTrue();
                Set<String> fields = new HashSet<>();
                node.fieldNames().forEachRemaining(fields::add);
                assertThat(fields).as(where + " の属性").isEqualTo(SNAPSHOT_FIELDS);
                String labelKey = text(node, "labelKey", false, where);
                assertThat(labelKey).as(where + " の labelKey").isNotBlank();
                String path = text(node, "path", false, where);
                String absolutePath = text(node, "absolutePath", true, where);
                String role = text(node, "requiredRole", false, where);
                items.put(key, new Item(key, absolutePath != null ? absolutePath : path,
                        text(node, "moduleSlug", true, where), role, text(node, "access", true, where)));
            });
            byScope.put(scope, items);
        }
        return byScope;
    }

    private static String text(JsonNode node, String field, boolean nullable, String where) {
        JsonNode value = node.get(field);
        if (nullable && value.isNull()) return null;
        assertThat(value.isTextual()).as(where + " の " + field + " は文字列" + (nullable ? "か null" : "")).isTrue();
        return value.asText();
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
