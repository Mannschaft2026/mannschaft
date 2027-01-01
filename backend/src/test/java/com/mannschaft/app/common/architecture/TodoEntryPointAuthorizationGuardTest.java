package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.fixtures.todoentry.TodoEntryFixtures;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.repository.Repository;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TODO の認可の番人（CMP-261230-1248。{@code docs/security/todo_access_policy_design.md} §3）。
 *
 * <h2>止めるもの</h2>
 * <ol>
 *   <li><b>登録漏れ</b>: {@code todo.controller} の全エンドポイントをコードから列挙し、窓口 {@code TodoAccessGuard} へ
 *       渡している操作（{@code TodoAction}）を求め、台帳 {@code todo_access/entry_actions.tsv} と突き合わせる。
 *       台帳に無い入口・操作が違う入口・消えた入口は不合格。操作が {@code -} の行は理由が要る。</li>
 *   <li><b>逆戻り</b>: 他機能が窓口を通らずに TODO の Service・Repository を呼ぶこと、TODO の処理が所属・ロール・担当者を
 *       自前で照合することを禁じる。例外は本クラスに理由付きで載せ、使われなくなった例外も不合格にする。{@code todo} の Service・Repository は
 *       コードから列挙するので、足したものは自動で対象になる。</li>
 *   <li><b>別スコープの参照</b>: TODO の親・プロジェクト・マイルストーンを、同じスコープのものかを照合せずに書くことを禁じる。</li>
 * </ol>
 *
 * <p>静的な検査なので、渡した操作が業務として正しいか・認可が処理より先かまでは分からない。それは実際に叩いて比べる
 * {@code TodoAccessPolicyMatrixIT} が確かめる。</p>
 */
@DisplayName("CMP-261230-1248 TODO の入口の認可の番人")
@Tag(ArchUnitTestTag.ARCHUNIT)
class TodoEntryPointAuthorizationGuardTest {

    private static final String TODO = "com.mannschaft.app.todo.";
    private static final String ACTION = TODO + "policy.TodoAction";
    private static final String GUARD = TODO + "security.TodoAccessGuard";
    private static final String POLICY = TODO + "policy.TodoAccessPolicy";
    private static final Set<String> AUTHORIZE_METHODS =
            Set.of("authorize", "findAuthorized", "authorizeScope", "filterAuthorized", "findViewableAssignedScopes");

    private static final Path REGISTRY = Path.of("src", "test", "resources", "todo_access", "entry_actions.tsv");

    /**
     * 他機能が窓口なしで呼んでよい {@code todo} の Service・Repository と理由。ここに無いものは、新しく足したものも
     * 含めてすべて「TODO を読み書きするもの」として扱う（一覧は {@link #todoDataClasses} がコードから求める）。
     */
    private static final Map<String, String> DATA_EXEMPT = Map.ofEntries(
            Map.entry("service.ProjectService", "プロジェクトの操作（CMP-261230-1248 の対象外）"),
            Map.entry("service.MilestoneGateService", "マイルストーンの操作（CMP-261230-1248 の対象外）"),
            Map.entry("service.ShiftBudgetOptionProjectReadService", "シフト予算の選択肢に出すプロジェクトの閲覧"),
            Map.entry("service.TodoStatusLabelService", "状態ラベルの定義（TODO への操作ではない）"),
            Map.entry("service.ShiftSlotTodoCreateService", "シフトの公開に伴うシステムの処理（利用者の操作ではない）"),
            Map.entry("service.ShiftSlotTodoCancelService", "シフトの割当解除に伴うシステムの処理（利用者の操作ではない）"),
            Map.entry("service.ShiftScheduleTodoArchiveService", "シフト表のアーカイブに伴うシステムの処理（利用者の操作ではない）"),
            Map.entry("service.TodoDueQueryService", "自分で窓口に尋ねてから返す"),
            Map.entry("service.TodoTeamContentCapQueryService", "自分で窓口に尋ねてから返す"),
            Map.entry("service.TodoWriteLifecycleService", "チーム・組織の生存確認だけ（TODO を読み書きしない）"),
            Map.entry("repository.ProjectRepository", "プロジェクトの表（CMP-261230-1248 の対象外）"),
            Map.entry("repository.ProjectMilestoneRepository", "マイルストーンの表（CMP-261230-1248 の対象外）"),
            Map.entry("repository.TodoStatusLabelRepository", "状態ラベルの定義の表"));

    /** TODO の親・プロジェクト・マイルストーンの列 → 書く前に通すべき照合。 */
    private static final Map<String, Set<String>> REFERENCE_CHECKS = Map.of(
            "parentId", Set.of(GUARD + "#requireParent", GUARD + "#requireParentFor"),
            "projectId", Set.of(GUARD + "#requireProject"),
            "milestoneId", Set.of(TODO + "repository.ProjectMilestoneRepository#findByIdAndProjectId"));

    /** 照合を自分で呼ばずに親・プロジェクト・マイルストーンを書いてよいクラス → 代わりに照合するクラス。 */
    private static final Map<String, String> REFERENCE_CHECKED_BY = Map.of(
            // 取引の中から todo の ProjectRepository へ届かせない（番人 D-3T）ため、入口で照合してから呼ぶ
            "com.mannschaft.app.quickmemo.service.QuickMemoConvertToTodoService",
            "com.mannschaft.app.quickmemo.controller.QuickMemoController");

    /** 他機能から TODO の Service・Repository を窓口なしで呼んでよいクラスと理由。 */
    private static final Map<String, String> FEATURE_EXEMPT = Map.of(
            "com.mannschaft.app.actionmemo.service.ActionMemoTodoWriteService",
            "認可の前に対象のスコープを決めてロックするだけ。可否は同じ処理の中で ActionMemoService が窓口に尋ねる",
            "com.mannschaft.app.actionmemo.service.ActionMemoPublishingService",
            "題名の埋め込みだけ。TodoService#findViewableTitle が窓口を通す",
            "com.mannschaft.app.dashboard.service.DashboardService",
            "凍結ストアの制約でコンストラクタを変えられない。可否は ScopeActionRequiredFacade 経由で TodoAccessPolicy に尋ねる",
            "com.mannschaft.app.quickmemo.service.QuickMemoConvertToTodoService",
            "自分の個人の TODO を新規に作るだけ（持ち主・担当者とも操作者本人）。利用者が指定できる他のものはプロジェクトだけで、"
                    + "入口の QuickMemoController が窓口の requireProject で照合する（REFERENCE_CHECKED_BY で見張る）",
            "com.mannschaft.app.shiftbudget.service.TodoBudgetLinkService",
            "シフト予算の紐付け。予算の管理者だけが使う別の権限で、TODO の中身は変えない");

    /** {@code todo} の中で、窓口以外が所属・ロール・担当者を照合してよいクラスと理由。 */
    private static final Map<String, String> SELF_CHECK_EXEMPT = Map.of(
            TODO + "security.ProjectAccessGuard", "プロジェクトの権限（CMP-261230-1248 の対象外）",
            TODO + "service.TodoStatusLabelService", "状態ラベルの定義の権限（TODO への操作ではない）",
            TODO + "controller.MilestoneGateController", "マイルストーンの権限（CMP-261230-1248 の対象外）",
            TODO + "service.ShiftBudgetOptionProjectReadService", "シフト予算の選択肢に出すプロジェクトの閲覧（TODO への操作ではない）",
            TODO + "service.TodoAssigneeService", "二重登録を断るための照合（可否の判定ではない）",
            TODO + "service.TodoDueQueryService", "担当している TODO かの絞り込み（可否は窓口に尋ねる）");

    private static final Set<String> MEMBERSHIP_CHECKERS = Set.of("com.mannschaft.app.common.ScopeContentAccessGate",
            "com.mannschaft.app.common.AccessControlService");

    // ───────── 本番 ─────────

    @Test
    @DisplayName("TODO の全エンドポイントが、台帳どおりの操作で窓口を通る（登録漏れ・食い違い・消えた行が無い）")
    void 全入口が台帳どおりの操作で認可される() throws IOException {
        Map<String, String> expected = new TreeMap<>();
        for (String line : Files.readAllLines(REGISTRY)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cells = line.split("\t", -1);
            assertThat(cells).as("台帳の列数（入口・操作・理由）: %s", line).hasSize(3);
            assertThat(cells[1].equals("-") && cells[2].isBlank()).as("操作が無い入口には理由が要る: %s", line).isFalse();
            assertThat(expected.put(cells[0], cells[1])).as("台帳の重複: %s", cells[0]).isNull();
        }
        Map<String, String> actual = entryActions(ProductionClasses.get(), TODO + "controller.");
        assertThat(actual).as("コードから求めた入口と操作（左）が台帳と一致すること。入口を足したら操作の名前を渡し、台帳に載せる")
                .containsExactlyEntriesOf(expected);
    }

    @Test
    @DisplayName("他機能は、窓口を通らずに TODO を読み書きしない")
    void 他機能は窓口を通る() {
        Set<String> violations = featureViolations(ProductionClasses.get());
        assertThat(violations).as("窓口を呼ばずに TODO の Service・Repository を使う他機能（例外は理由付きで登録したものだけ。"
                + "余る例外も不合格）").containsExactlyInAnyOrderElementsOf(FEATURE_EXEMPT.keySet());
    }

    @Test
    @DisplayName("TODO の処理は、所属・ロール・担当者を自前で照合しない")
    void 自前の照合が無い() {
        Set<String> violations = selfCheckViolations(ProductionClasses.get().stream()
                .filter(javaClass -> javaClass.getName().startsWith(TODO)).toList());
        assertThat(violations).as("窓口以外で照合しているクラス（例外は理由付きで登録したものだけ。余る例外も不合格）")
                .containsExactlyInAnyOrderElementsOf(SELF_CHECK_EXEMPT.keySet());
    }

    @Test
    @DisplayName("窓口なしで呼んでよい Service・Repository の一覧に、消えたものが残っていない")
    void 例外の一覧に余りが無い() {
        assertThat(DATA_EXEMPT.keySet()).isSubsetOf(todoDataCandidates());
        assertThat(todoDataClasses()).as("列挙が効いていること")
                .contains(TODO + "service.TodoService", TODO + "repository.TodoRepository");
    }

    @Test
    @DisplayName("TODO の親・プロジェクト・マイルストーンは、同じスコープのものかを照合してから書く")
    void 参照先を照合してから書く() {
        JavaClasses classes = ProductionClasses.get();
        assertThat(referenceViolations(classes)).as("照合を呼ばずに書くクラス（例外は代わりに照合するクラスと組で登録する。"
                + "余る例外も不合格）").containsExactlyInAnyOrderElementsOf(REFERENCE_CHECKED_BY.keySet());
        REFERENCE_CHECKED_BY.forEach((writer, checker) -> {
            JavaClass checking = classes.get(checker);
            assertThat(calledMethods(checking)).as("%s の代わりに照合するクラス", writer)
                    .contains(GUARD + "#requireProject");
            assertThat(classes.get(writer).getDirectDependenciesToSelf().stream()
                    .map(dependency -> dependency.getOriginClass().getName()).filter(name -> !name.startsWith(writer)))
                    .as("%s を呼ぶのは、照合するクラスだけ", writer).containsOnly(checker);
        });
    }

    // ───────── 自己検査（番人が本当に不合格にすること） ─────────

    @Nested
    @DisplayName("自己検査")
    class SelfCheck {

        private final JavaClasses fixtures =
                new ClassFileImporter().importPackagesOf(TodoEntryFixtures.class);

        @Test
        @DisplayName("認可を通らない入口・操作の名前に触れるだけの入口は「操作なし」になる（台帳に無ければ不合格）")
        void 認可の無い入口を見つける() {
            assertThat(entryActions(fixtures, TodoEntryFixtures.class.getName())).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "TodoEntryFixtures$CompliantController#direct", "VIEW",
                    "TodoEntryFixtures$CompliantController#delegated", "EDIT",
                    "TodoEntryFixtures$RogueController#unauthorized", "-",
                    "TodoEntryFixtures$RogueController#nameOnly", "-"));
        }

        @Test
        @DisplayName("窓口を通らずに TODO を読み書きする他機能（ラムダの中を含む）を見つける")
        void 窓口を通らない他機能を見つける() {
            assertThat(featureViolations(fixtures)).containsExactlyInAnyOrder(
                    TodoEntryFixtures.RogueFeature.class.getName(), TodoEntryFixtures.RogueController.class.getName());
        }

        @Test
        @DisplayName("照合を呼ばずに親・プロジェクトを書くクラスを見つける")
        void 照合の無い書き込みを見つける() {
            assertThat(referenceViolations(fixtures))
                    .containsExactly(TodoEntryFixtures.RogueReferenceWriter.class.getName());
        }

        @Test
        @DisplayName("自前の照合を見つける")
        void 自前の照合を見つける() {
            assertThat(selfCheckViolations(fixtures))
                    .containsExactly(TodoEntryFixtures.RogueSelfCheck.class.getName());
        }
    }

    // ───────── 判定（自己検査と本番で共用） ─────────

    /** 入口（{@code 単純名#メソッド}）→ 窓口へ渡している操作（カンマ区切り。無ければ {@code -}）。 */
    static Map<String, String> entryActions(JavaClasses classes, String classNamePrefix) {
        Map<String, List<JavaAccess<?>>> accesses = accessesByMethod(classes);
        Map<String, String> result = new TreeMap<>();
        for (JavaClass javaClass : classes) {
            if (!javaClass.getName().startsWith(classNamePrefix)) {
                continue;
            }
            for (JavaMethod method : javaClass.getMethods()) {
                if (ControllerEndpoints.areMappingEndpointsOfControllerClasses().test(method)) {
                    Set<String> actions = reachableActions(keyOf(method), accesses);
                    String simpleName = javaClass.getName().substring(javaClass.getPackageName().length() + 1);
                    result.merge(simpleName + "#" + method.getName(),
                            actions.isEmpty() ? "-" : String.join(",", actions),
                            (a, b) -> a.equals(b) ? a : a + "|" + b);
                }
            }
        }
        return result;
    }

    /** 入口から呼び出しをたどり、「窓口を呼ぶメソッド」が触れている操作だけを集める。窓口・ポリシーの内側には入らない。 */
    private static Set<String> reachableActions(String start, Map<String, List<JavaAccess<?>>> accesses) {
        Set<String> actions = new TreeSet<>();
        Set<String> visited = new HashSet<>(Set.of(start));
        Deque<String> queue = new ArrayDeque<>(visited);
        while (!queue.isEmpty()) {
            List<JavaAccess<?>> own = accesses.getOrDefault(queue.remove(), List.of());
            if (own.stream().anyMatch(TodoEntryPointAuthorizationGuardTest::isAuthorizeCall)) {
                own.stream().filter(access -> access.getTargetOwner().getName().equals(ACTION))
                        .map(access -> access.getTarget().getName())
                        .filter(name -> name.equals(name.toUpperCase(java.util.Locale.ROOT))).forEach(actions::add);
                if (own.stream().anyMatch(access -> isAuthorizeCall(access)
                        && access.getTarget().getName().equals("findViewableAssignedScopes"))) {
                    actions.add("VIEW");
                }
            }
            for (JavaAccess<?> access : own) {
                String owner = access.getTargetOwner().getName();
                String key = owner + "#" + access.getTarget().getName();
                if (!owner.equals(GUARD) && !owner.equals(POLICY) && accesses.containsKey(key) && visited.add(key)) {
                    queue.add(key);
                }
            }
        }
        return actions;
    }

    /** 窓口を呼ばずに TODO の Service・Repository を使う、{@code todo} の外の最上位クラス。 */
    static Set<String> featureViolations(JavaClasses classes) {
        Set<String> todoData = todoDataClasses();
        Set<String> users = new TreeSet<>();
        Set<String> authorized = new HashSet<>();
        for (JavaClass javaClass : classes) {
            if (javaClass.getName().startsWith(TODO)) {
                continue;
            }
            for (JavaAccess<?> access : javaClass.getAccessesFromSelf()) {
                String owner = access.getTargetOwner().getName();
                if (isAuthorizeCall(access)) {
                    authorized.add(javaClass.getName());
                } else if (todoData.contains(owner)) {
                    users.add(javaClass.getName());
                }
            }
        }
        users.removeAll(authorized);
        return users;
    }

    /** 親・プロジェクト・マイルストーンのどれかを、対応する照合を呼ばずに書くクラス。 */
    static Set<String> referenceViolations(JavaClasses classes) {
        Set<String> violations = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (javaClass.getName().startsWith(TODO + "entity.")) {
                continue;
            }
            Set<String> called = calledMethods(javaClass);
            REFERENCE_CHECKS.forEach((column, checks) -> {
                if (called.contains(TODO + "entity.TodoEntity$TodoEntityBuilder#" + column)
                        && checks.stream().noneMatch(called::contains)) {
                    violations.add(javaClass.getName());
                }
            });
        }
        return violations;
    }

    private static Set<String> calledMethods(JavaClass javaClass) {
        return javaClass.getMethodCallsFromSelf().stream()
                .map(call -> call.getTargetOwner().getName() + "#" + call.getName()).collect(Collectors.toSet());
    }

    /** {@code todo} の Service・Repository すべて（{@code TODO} からの相対名）。 */
    private static Set<String> todoDataCandidates() {
        return ProductionClasses.get().stream()
                .filter(javaClass -> javaClass.getName().startsWith(TODO + "service.")
                                && javaClass.isAnnotatedWith(Service.class)
                        || javaClass.getName().startsWith(TODO + "repository.")
                                && javaClass.isAssignableTo(Repository.class))
                .map(javaClass -> javaClass.getName().substring(TODO.length()))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** 他機能が使うなら窓口を通すべき、{@code todo} の Service・Repository。 */
    private static Set<String> todoDataClasses() {
        return todoDataCandidates().stream().filter(name -> !DATA_EXEMPT.containsKey(name))
                .map(name -> TODO + name).collect(Collectors.toSet());
    }

    static Set<String> selfCheckViolations(Iterable<JavaClass> classes) {
        Set<String> violations = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            if (javaClass.getName().equals(GUARD) || javaClass.getName().equals(POLICY)) {
                continue;
            }
            boolean checks = javaClass.getMethodCallsFromSelf().stream().anyMatch(call ->
                    MEMBERSHIP_CHECKERS.contains(call.getTargetOwner().getName())
                            || (call.getTargetOwner().getName().equals(TODO + "repository.TodoAssigneeRepository")
                                    && call.getName().equals("existsByTodoIdAndUserId")));
            if (checks) {
                violations.add(javaClass.getName());
            }
        }
        return violations;
    }

    private static boolean isAuthorizeCall(JavaAccess<?> access) {
        return access.getTargetOwner().getName().equals(GUARD) && AUTHORIZE_METHODS.contains(access.getTarget().getName());
    }

    /** メソッドごとの、自分が行うアクセス（ラムダの中は外側のメソッドのものとして数える）。 */
    private static Map<String, List<JavaAccess<?>>> accessesByMethod(JavaClasses classes) {
        return classes.stream()
                .filter(javaClass -> javaClass.getName().startsWith("com.mannschaft.app"))
                .flatMap(javaClass -> javaClass.getAccessesFromSelf().stream())
                .collect(Collectors.groupingBy(access -> keyOf(access.getOrigin()), HashMap::new,
                        Collectors.toCollection(ArrayList::new)));
    }

    private static String keyOf(JavaCodeUnit unit) {
        String name = unit.getName();
        if (name.startsWith("lambda$")) {
            name = name.split("\\$")[1];
        }
        return unit.getOwner().getName() + "#" + name;
    }
}
