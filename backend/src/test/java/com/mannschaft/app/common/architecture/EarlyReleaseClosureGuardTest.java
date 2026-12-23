package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.mannschaft.app.common.architecture.JavaSourceScanningUtils.maskCommentsAndLiterals;
import static com.mannschaft.app.common.architecture.JavaSourceScanningUtils.maskCommentsOnly;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 先行リリースの範囲外 API 閉鎖の番人（陣 A1・受け入れ条件 AC10）。
 *
 * <h2>何を守るか</h2>
 * <p>先行リリースでは「範囲内」と定めたパッケージ以外の API を、1つの閉鎖キー
 * {@value #CLOSURE_KEY} で閉じる。範囲内パッケージの一覧は
 * {@code docs/features/early_release/scope-in.txt} を正本とし、棚卸しスクリプト
 * （{@code docs/features/early_release/scripts/extract_inventory.py}）と本番人が共通に読む。
 * 新しいトップレベルパッケージは scope-in.txt に載せない限り<b>既定で範囲外（閉鎖側）</b>になる。</p>
 *
 * <ul>
 *   <li>(a) 範囲外（全トップレベルパッケージ − scope-in.txt）の全 {@code @RestController} が、
 *       <b>クラス単位</b>の {@code @RequireFeature} に閉鎖キーを文字列リテラルで含む
 *       （メソッド単位だけでは足りない。新しく足したメソッドが素通りするため）。</li>
 *   <li>(b) 範囲内の Controller（範囲内パッケージ、および Controller 単位の例外）は閉鎖キーを使わない。
 *       ただし範囲内 Controller の一部のメソッドだけが範囲外の機能（例: 決済）に当たる場合は、そのメソッドに限り
 *       <b>メソッド単位</b>の閉鎖キーを許す。許すメソッドは {@code docs/features/early_release/scope-in-method-closures.txt}
 *       （{@code パス#メソッド名}）に理由つきで載せ、実ファイルの閉鎖メソッドの集合と完全一致させる（陣 A3-2 で追加）。
 *       クラス単位の閉鎖キーは従来どおり不可。</li>
 *   <li>(h) メソッド単位の閉鎖の一覧の各要素が、範囲内の実在ファイルで、そのメソッドがメソッド単位の閉鎖キーを持つ。</li>
 *   <li>(c) Controller 単位の例外一覧（scope-in.txt の {@code /} を含む行。例:
 *       {@code matching/controller/MasterDataController.java}）の各要素が実在する
 *       {@code @RestController} で、かつ範囲外パッケージに属する（範囲内パッケージの中に例外を書いても意味が無い）。</li>
 *   <li>(d) 走査件数の下限（範囲外 {@code @RestController} が {@value #MIN_OUT_OF_SCOPE_CONTROLLERS} 件以上）。
 *       走査の退行（パス解決の誤り・正規表現の崩れ）で 0 件になり「違反 0 = 緑」になるのを防ぐ。
 *       合成入力の陽性/陰性対照は {@link SyntheticControls}。</li>
 *   <li>(e) {@code docs/features/early_release/inventory.md} の「(a) 範囲外 {@code @RestController} ファイル数」
 *       （全体合計表）が実測と一致する（棚卸しの再生成漏れを検出する）。</li>
 *   <li>(g)（陣 A2 で拡張）{@code @RestController} でない素の {@code @Controller} でも、{@code @RequestMapping} 系
 *       （{@code @GetMapping} 等）を持てば HTTP の入口であり、(a) と同じくクラス単位の閉鎖キーを要する
 *       （A1 時点で {@code village/controller/VillageLobbyPresenceController} の
 *       {@code GET /api/v1/villages/{id}/lobby/presence} が素通りしていた）。件数 (d)(e) は
 *       {@code @RestController} だけを数える（inventory.md の (a) と同じ定義を保つ）。</li>
 * </ul>
 *
 * <h2>scope-in.txt の書式</h2>
 * <ul>
 *   <li>1 行 1 要素。{@code #} 以降はコメント、空行は無視。</li>
 *   <li>{@code /} を含まない行: 範囲内のトップレベルパッケージ名（{@code com.mannschaft.app.<名前>}）。</li>
 *   <li>{@code /} を含む行: パッケージ単位では範囲外のまま、Controller 単位だけ範囲内にする例外。
 *       {@code backend/src/main/java/com/mannschaft/app/} からの相対パス（{@code .java} まで）。</li>
 * </ul>
 */
@DisplayName("先行リリース 範囲外 API 閉鎖の番人（AC10）")
class EarlyReleaseClosureGuardTest {

    static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
    static final int MIN_OUT_OF_SCOPE_CONTROLLERS = 500;

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final Path METHOD_CLOSURES = Paths.get("docs/features/early_release/scope-in-method-closures.txt");
    private static final Path INVENTORY = Paths.get("docs/features/early_release/inventory.md");
    private static final Path APP_ROOT = Paths.get("backend/src/main/java/com/mannschaft/app");

    /** トップレベル型宣言の先頭（ここより前がクラス注釈の領域）。 */
    private static final Pattern TYPE_DECLARATION = Pattern.compile(
            "(?<![\\w.$])(?:class|interface|enum|record)\\s+[A-Za-z_$][\\w$]*");
    private static final Pattern REST_CONTROLLER = Pattern.compile("@(?:[\\w.]+\\.)?RestController\\b");
    /** 素の {@code @Controller}（{@code @RestController}・{@code @ControllerAdvice} には当たらない）。 */
    private static final Pattern MVC_CONTROLLER = Pattern.compile("@(?:[\\w.]+\\.)?Controller\\b(?!\\.)");
    /** HTTP の入口であることを示す {@code @RequestMapping} 系注釈。 */
    private static final Pattern REQUEST_MAPPING_FAMILY = Pattern.compile(
            "@(?:[\\w.]+\\.)?(?:Request|Get|Post|Put|Patch|Delete)Mapping\\b");
    private static final Pattern REQUIRE_FEATURE = Pattern.compile(
            "@(?:[\\w.]+\\.)?RequireFeature\\s*\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern STRING_LITERAL = Pattern.compile("\"([^\"\\\\]*)\"");
    private static final Pattern INVENTORY_TOTAL = Pattern.compile(
            "\\|\\s*\\(a\\) 範囲外 `@RestController` ファイル数\\s*\\|\\s*(\\d+)\\s*\\|");

    // =====================================================================
    // 実ファイルに対する判定 (a)〜(e)
    // =====================================================================

    @Test
    @DisplayName("(a)(g) 範囲外の全 @RestController と @RequestMapping 系を持つ @Controller がクラス単位 @RequireFeature に閉鎖キーを含む")
    void a_範囲外の全RestControllerがクラス単位で閉鎖キーを含む() {
        Result result = analyze(readSources(), readScopeIn());

        assertThat(result.missingClosure())
                .as("クラス単位の @RequireFeature に \"%s\" を持たない範囲外 @RestController／HTTP 入口を持つ @Controller（%d 件）。"
                                + "範囲内にするなら docs/features/early_release/scope-in.txt に足す",
                        CLOSURE_KEY, result.missingClosure().size())
                .isEmpty();
    }

    @Test
    @DisplayName("(b) 範囲内の Controller（範囲内パッケージ・Controller 単位の例外）は閉鎖キーを使わない")
    void b_範囲内のControllerは閉鎖キーを使わない() {
        Result result = analyze(readSources(), readScopeIn());

        assertThat(result.inScopeUsingClosure())
                .as("範囲内なのに閉鎖キー \"%s\" を使っているファイル", CLOSURE_KEY)
                .isEmpty();
    }

    @Test
    @DisplayName("(h) メソッド単位の閉鎖の一覧の要素が範囲内の実在ファイルで、そのメソッドがメソッド単位の閉鎖キーを持つ")
    void h_メソッド単位の閉鎖の一覧が実在する() {
        ScopeIn scopeIn = readScopeIn();
        Result result = analyze(readSources(), scopeIn);

        assertThat(scopeIn.methodClosures())
                .as("scope-in-method-closures.txt（陣 A3-2: 通知クレジットの購入 2 メソッド、陣 A3-4: チーム・組織のサポーター、フォロー中チーム一覧、サポーター氏名開示の設定、公開イベント）")
                .contains("notification/credit/controller/NotificationCreditController.java#listPackages",
                        "notification/credit/controller/NotificationCreditController.java#createCheckout",
                        "team/controller/TeamController.java#followTeam",
                        "organization/controller/OrganizationController.java#followOrganization",
                        "social/controller/UserFollowController.java#getFollowedTeams",
                        "publicview/controller/AdminSupporterNameDisclosureController.java#patchTeamDisclosure",
                        "publicview/controller/PublicEventController.java#listTeamEvents")
                .doesNotContain("social/controller/TeamFriendsController.java#follow");
        assertThat(result.invalidMethodClosures())
                .as("実在しない・範囲外・メソッド単位の閉鎖キーを持たない一覧の要素")
                .isEmpty();
    }

    @Test
    @DisplayName("(c) Controller 単位の例外一覧の要素が実在し、範囲外パッケージの @RestController である")
    void c_例外一覧の要素が実在する() {
        ScopeIn scopeIn = readScopeIn();
        Result result = analyze(readSources(), scopeIn);

        assertThat(scopeIn.controllerExceptions())
                .as("scope-in.txt の Controller 単位の例外（少なくとも matching/controller/MasterDataController.java）")
                .contains("matching/controller/MasterDataController.java");
        assertThat(result.invalidExceptions())
                .as("実在しない・@RestController でない・範囲内パッケージに属する例外")
                .isEmpty();
    }

    @Test
    @DisplayName("(d) 走査件数の下限: 範囲外 @RestController を 500 件以上走査している")
    void d_走査件数が下限以上() {
        Map<String, String> sources = readSources();
        Result result = analyze(sources, readScopeIn());

        assertThat(sources.size()).as("走査した .java の総数").isGreaterThan(5_000);
        assertThat(result.outOfScopeControllers())
                .as("範囲外 @RestController の走査件数（退行で 0 件→違反 0 で緑、を防ぐ下限）")
                .hasSizeGreaterThanOrEqualTo(MIN_OUT_OF_SCOPE_CONTROLLERS);
        assertThat(result.inScopeControllers())
                .as("範囲内 @RestController の走査件数（範囲内側も走査できていること）")
                .isNotEmpty();
    }

    @Test
    @DisplayName("(e) inventory.md の (a) 範囲外 @RestController 件数が実測と一致する")
    void e_inventoryの件数が実測と一致する() throws IOException {
        Result result = analyze(readSources(), readScopeIn());
        String inventory = Files.readString(resolve(INVENTORY), StandardCharsets.UTF_8);
        Matcher matcher = INVENTORY_TOTAL.matcher(inventory);

        assertThat(matcher.find()).as("inventory.md の全体合計表に (a) の行がある").isTrue();
        assertThat(Integer.parseInt(matcher.group(1)))
                .as("inventory.md の (a) 合計（Controller 単位の例外を除く）と実測。"
                        + "ずれたら extract_inventory.py で再生成する")
                .isEqualTo(result.outOfScopeControllers().size());
    }

    @Test
    @DisplayName("(h) scope-in.txt の範囲内パッケージ行はすべて実在するトップレベルパッケージ（実在しない名前で範囲を表記しない）")
    void h_範囲内パッケージ行が実在する() {
        Path root = resolve(APP_ROOT);
        List<String> phantom = readScopeIn().packages().stream()
                .filter(pkg -> !Files.isDirectory(root.resolve(pkg)))
                .sorted()
                .toList();

        assertThat(phantom)
                .as("scope-in.txt に載るが backend/src/main/java/com/mannschaft/app/ 直下に実在しないパッケージ"
                        + "（例: i18n は common/i18n が実体で common に含まれる）")
                .isEmpty();
    }

    @Test
    @DisplayName("(A3-6) 編入: scopefolder・proxy・mail・health は範囲内パッケージ、family は CareLink 系 3 Controller だけ範囲内")
    void a36_マスター裁可の編入が正本に載る() {
        ScopeIn scopeIn = readScopeIn();

        assertThat(scopeIn.packages())
                .as("マスター裁可（2026-12-06）1・5 と README「残る懸念」で範囲内へ編入するパッケージ")
                .contains("scopefolder", "proxy", "mail", "health")
                .as("family はパッケージ単位では範囲外のまま（記念日・買い物リスト等は閉じる）")
                .doesNotContain("family");
        assertThat(scopeIn.controllerExceptions())
                .as("Guardianship の子アカウント切替・代理操作が依存する family の CareLink 部分")
                .contains("family/controller/CareLinkController.java",
                        "family/controller/PublicCareLinkController.java",
                        "family/controller/TeamCareOverrideController.java");
    }

    @Test
    @DisplayName("(A4-5 AC-0a) 編入: seal は SealController だけ範囲内（一覧・再生成）。残り 6 メソッドはメソッド単位で閉鎖、押印ログ・運営は範囲外のまま")
    void a45_印鑑の一覧と再生成だけを編入する() {
        ScopeIn scopeIn = readScopeIn();
        Result result = analyze(readSources(), scopeIn);
        String seal = "seal/controller/SealController.java";

        assertThat(scopeIn.packages())
                .as("seal はパッケージ単位では範囲外のまま（押印ログ・運営の一括再生成は閉じる）")
                .doesNotContain("seal");
        assertThat(scopeIn.controllerExceptions())
                .as("陣 A4-5 Q1 裁可（2026-12-17）: 回覧板の押印に要る自分の印鑑の一覧・再生成")
                .contains(seal)
                .doesNotContain("seal/controller/SealStampController.java", "seal/controller/SealAdminController.java");
        assertThat(scopeIn.methodClosures().stream().filter(e -> e.startsWith(seal + "#")).toList())
                .as("SealController のうち閉じたままにする 6 メソッド（一覧 listSeals・再生成 regenerateSeals は載せない）")
                .containsExactlyInAnyOrder(
                        seal + "#getScopeDefaults", seal + "#updateScopeDefaults",
                        seal + "#getSeal", seal + "#createSeal", seal + "#updateSeal", seal + "#deleteSeal");
        assertThat(result.inScopeControllers()).as("SealController は範囲内 Controller として走査される").contains(seal);
        assertThat(result.outOfScopeControllers())
                .as("押印ログ・運営の Controller は範囲外のまま（クラス単位の閉鎖キーは (a) で照合）")
                .contains("seal/controller/SealStampController.java", "seal/controller/SealAdminController.java")
                .doesNotContain(seal);
    }

    @Test
    @DisplayName("(AC10) 実ファイルから閉鎖キーを1つ外した合成入力は (a) で赤になる")
    void 実ファイルから注釈を1つ外すと赤になる() {
        Map<String, String> sources = readSources();
        ScopeIn scopeIn = readScopeIn();
        Result before = analyze(sources, scopeIn);
        assertThat(before.outOfScopeControllers()).as("対照に使う範囲外 Controller がある").isNotEmpty();

        String victim = before.outOfScopeControllers().iterator().next();
        assertThat(before.missingClosure())
                .as("対照の前提: 外す前の %s は閉鎖キーを持っている", victim)
                .doesNotContain(victim);

        Map<String, String> mutated = new TreeMap<>(sources);
        mutated.put(victim, sources.get(victim).replace("\"" + CLOSURE_KEY + "\"", "\"FEATURE_SHIFT_ENABLED\""));
        Result after = analyze(mutated, scopeIn);

        assertThat(after.missingClosure())
                .as("閉鎖キーを外した %s を (a) が検出する", victim)
                .contains(victim);
    }

    // =====================================================================
    // 合成入力の陽性/陰性対照（判定ロジックそのものの試験。実ファイルの状態に依らず緑）
    // =====================================================================

    @Nested
    @DisplayName("合成入力の陽性/陰性対照")
    class SyntheticControls {

        private final ScopeIn scope = new ScopeIn(
                Set.of("team", "auth"),
                Set.of("matching/controller/MasterDataController.java"));

        @Test
        @DisplayName("陽性: クラス単位に閉鎖キー（単独・配列・FQCN 注釈）を持つ範囲外 Controller は違反にならない")
        void 陽性_クラス単位の閉鎖キーは合格() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("event/controller/A.java", """
                    package x;
                    @RestController
                    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                    @RequestMapping("/a")
                    public class A { @GetMapping public void get() {} }
                    """);
            sources.put("shiftbudget/controller/B.java", """
                    @RequireFeature({"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
                    @RestController
                    public class B { @GetMapping public void get() {} }
                    """);
            sources.put("market/controller/C.java", """
                    @org.springframework.web.bind.annotation.RestController
                    @com.mannschaft.app.common.featuregate.RequireFeature(value = {
                            "FEATURE_EXTENDED_SCOPE_ENABLED"
                    })
                    public final class C {
                      @RequireFeature("FEATURE_MARKET_ENABLED") @GetMapping public void get() {}
                    }
                    """);
            sources.put("team/controller/InScope.java", """
                    @RestController public class InScope { @GetMapping public void get() {} }
                    """);
            sources.put("matching/controller/MasterDataController.java", """
                    @RestController public class MasterDataController { @GetMapping public void get() {} }
                    """);
            sources.put("event/service/NotAController.java", """
                    @Service public class NotAController { }
                    """);

            Result result = analyze(sources, scope);

            assertThat(result.missingClosure()).isEmpty();
            assertThat(result.inScopeUsingClosure()).isEmpty();
            assertThat(result.invalidExceptions()).isEmpty();
            assertThat(result.outOfScopeControllers())
                    .containsExactlyInAnyOrder("event/controller/A.java", "shiftbudget/controller/B.java",
                            "market/controller/C.java");
            assertThat(result.inScopeControllers())
                    .containsExactlyInAnyOrder("team/controller/InScope.java",
                            "matching/controller/MasterDataController.java");
        }

        @Test
        @DisplayName("陰性(a): 注釈なし・メソッド単位のみ・別キー・コメント内・クラス本体内の注釈は違反")
        void 陰性_閉鎖キーが無い範囲外Controllerは違反() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("event/controller/NoAnnotation.java", """
                    @RestController public class NoAnnotation { @GetMapping public void get() {} }
                    """);
            sources.put("event/controller/MethodOnly.java", """
                    @RestController public class MethodOnly {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void get() {}
                    }
                    """);
            sources.put("event/controller/OtherKey.java", """
                    @RestController @RequireFeature("FEATURE_SHIFT_ENABLED") public class OtherKey { }
                    """);
            sources.put("event/controller/Commented.java", """
                    @RestController
                    // @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                    /* @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") */
                    public class Commented { }
                    """);
            sources.put("event/controller/ConstantRef.java", """
                    @RestController @RequireFeature(Keys.EXTENDED_SCOPE) public class ConstantRef { }
                    """);
            sources.put("brandnewpkg/controller/NewPackage.java", """
                    @RestController public class NewPackage { }
                    """);

            Result result = analyze(sources, scope);

            assertThat(result.missingClosure()).containsExactlyInAnyOrder(
                    "event/controller/NoAnnotation.java",
                    "event/controller/MethodOnly.java",
                    "event/controller/OtherKey.java",
                    "event/controller/Commented.java",
                    "event/controller/ConstantRef.java",
                    "brandnewpkg/controller/NewPackage.java");
        }

        @Test
        @DisplayName("陰性(b): 範囲内パッケージ・Controller 単位の例外が閉鎖キーを使うと違反")
        void 陰性_範囲内が閉鎖キーを使うと違反() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("team/controller/ClassLevel.java", """
                    @RestController @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") public class ClassLevel { }
                    """);
            sources.put("auth/controller/MethodLevel.java", """
                    @RestController public class MethodLevel {
                      @RequireFeature({"FEATURE_X_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"}) @GetMapping public void g() {}
                    }
                    """);
            sources.put("matching/controller/MasterDataController.java", """
                    @RestController @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                    public class MasterDataController { }
                    """);

            Result result = analyze(sources, scope);

            assertThat(result.inScopeUsingClosure()).containsExactlyInAnyOrder(
                    "team/controller/ClassLevel.java",
                    "auth/controller/MethodLevel.java",
                    "matching/controller/MasterDataController.java");
        }

        @Test
        @DisplayName("(b)(h) 陽性: 一覧に載せたメソッドだけがメソッド単位の閉鎖キーを持つ範囲内 Controller は違反にならない")
        void 陽性_一覧に載せたメソッド単位の閉鎖は合格() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("team/controller/Credit.java", """
                    @RestController
                    public class Credit {
                      @GetMapping("/balance") public Object balance() { return null; }
                      @AuthorizedByPathConfig("anyRequest().authenticated()")
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                      @GetMapping("/packages")
                      public ResponseEntity<List<String>> listPackages() { return null; }
                      @PostMapping("/checkout") @RequireFeature({"FEATURE_EXTENDED_SCOPE_ENABLED"})
                      public ResponseEntity<Object> createCheckout(@PathVariable Long orgId, @Valid @RequestBody Object r) {
                        return null;
                      }
                    }
                    """);

            Result result = analyze(sources, new ScopeIn(Set.of("team"), Set.of(),
                    Set.of("team/controller/Credit.java#listPackages", "team/controller/Credit.java#createCheckout")));

            assertThat(result.inScopeUsingClosure()).isEmpty();
            assertThat(result.invalidMethodClosures()).isEmpty();
        }

        @Test
        @DisplayName("(b)(h) 陰性: 一覧に無いメソッド単位の閉鎖・クラス単位の閉鎖・閉鎖キーを持たない一覧の要素・範囲外の要素は違反")
        void 陰性_メソッド単位の閉鎖の一覧と実ファイルの不一致() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("team/controller/Unlisted.java", """
                    @RestController public class Unlisted {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void listed() {}
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void unlisted() {}
                    }
                    """);
            sources.put("team/controller/ClassLevel.java", """
                    @RestController @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") public class ClassLevel {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void m() {}
                    }
                    """);
            sources.put("team/controller/NotAnnotated.java", """
                    @RestController public class NotAnnotated { @GetMapping public void m() {} }
                    """);
            sources.put("event/controller/OutOfScope.java", """
                    @RestController @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") public class OutOfScope {
                      @GetMapping public void m() {}
                    }
                    """);

            Result result = analyze(sources, new ScopeIn(Set.of("team"), Set.of(), Set.of(
                    "team/controller/Unlisted.java#listed",
                    "team/controller/ClassLevel.java#m",
                    "team/controller/NotAnnotated.java#m",
                    "team/controller/Missing.java#m",
                    "event/controller/OutOfScope.java#m")));

            assertThat(result.inScopeUsingClosure()).containsExactlyInAnyOrder(
                    "team/controller/Unlisted.java", "team/controller/ClassLevel.java");
            assertThat(result.invalidMethodClosures()).containsExactlyInAnyOrder(
                    "team/controller/NotAnnotated.java#m",
                    "team/controller/Missing.java#m",
                    "event/controller/OutOfScope.java#m");
        }

        @Test
        @DisplayName("(b)(h) Controller 単位の例外でも、一覧どおりのメソッド単位の閉鎖は合格し、載せずに閉じる・載せたのに閉じない・クラス単位の閉鎖は違反（陣 A4-5）")
        void 例外Controllerのメソッド単位の閉鎖() {
            String ok = """
                    @RestController
                    @RequestMapping("/api/v1/users/{userId}/seals")
                    public class SealController {
                      @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "x")
                      @GetMapping public Object listSeals(@PathVariable Long userId) { return null; }
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                      @GetMapping("/scope-defaults") public Object getScopeDefaults(@PathVariable Long userId) { return null; }
                    }
                    """;
            String unlisted = """
                    @RestController public class Unlisted {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void listed() {}
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void unlisted() {}
                    }
                    """;
            String classLevel = """
                    @RestController @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") public class ClassLevel {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void m() {}
                    }
                    """;
            String notClosed = "@RestController public class NotClosed { @GetMapping public void m() {} }";
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("seal/controller/SealController.java", ok);
            sources.put("seal/controller/Unlisted.java", unlisted);
            sources.put("seal/controller/ClassLevel.java", classLevel);
            sources.put("seal/controller/NotClosed.java", notClosed);

            Result result = analyze(sources, new ScopeIn(Set.of("team"),
                    Set.of("seal/controller/SealController.java", "seal/controller/Unlisted.java",
                            "seal/controller/ClassLevel.java", "seal/controller/NotClosed.java"),
                    Set.of("seal/controller/SealController.java#getScopeDefaults",
                            "seal/controller/Unlisted.java#listed",
                            "seal/controller/ClassLevel.java#m",
                            "seal/controller/NotClosed.java#m")));

            assertThat(result.inScopeUsingClosure())
                    .as("載せずに閉じる（Unlisted#unlisted）・クラス単位の閉鎖（ClassLevel）")
                    .containsExactlyInAnyOrder("seal/controller/Unlisted.java", "seal/controller/ClassLevel.java");
            assertThat(result.invalidMethodClosures())
                    .as("載せたのに閉じない（NotClosed#m）")
                    .containsExactly("seal/controller/NotClosed.java#m");
            assertThat(result.missingClosure()).as("例外 Controller は (a) の対象外").isEmpty();
            assertThat(result.invalidExceptions()).isEmpty();
        }

        @Test
        @DisplayName("陰性(c): 実在しない・@RestController でない・範囲内パッケージの例外は違反")
        void 陰性_例外一覧の不正() {
            ScopeIn badScope = new ScopeIn(
                    Set.of("team"),
                    Set.of("matching/controller/Missing.java",
                            "matching/service/NotController.java",
                            "team/controller/AlreadyInScope.java"));
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("matching/service/NotController.java", "@Service public class NotController { }");
            sources.put("team/controller/AlreadyInScope.java", "@RestController public class AlreadyInScope { }");

            Result result = analyze(sources, badScope);

            assertThat(result.invalidExceptions()).containsExactlyInAnyOrder(
                    "matching/controller/Missing.java",
                    "matching/service/NotController.java",
                    "team/controller/AlreadyInScope.java");
        }

        @Test
        @DisplayName("scope-in.txt の書式: コメント・空行を無視し、/ を含む行を Controller 単位の例外として読む")
        void scopeInの書式() {
            ScopeIn parsed = parseScopeIn("""
                    # 範囲内パッケージ
                    auth
                      team   # 末尾コメント

                    matching/controller/MasterDataController.java
                    """);

            assertThat(parsed.packages()).containsExactlyInAnyOrder("auth", "team");
            assertThat(parsed.controllerExceptions())
                    .containsExactly("matching/controller/MasterDataController.java");
        }

        @Test
        @DisplayName("(g) 陰性: @RequestMapping 系を持つ範囲外の素の @Controller も、クラス単位の閉鎖キーが無ければ違反")
        void g_陰性_素のControllerでHTTP入口を持つものは違反() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("village/controller/LobbyLike.java", """
                    @Controller
                    public class LobbyLike {
                      @GetMapping("/api/v1/villages/{id}/lobby/presence") @ResponseBody public Object get() { return null; }
                      @MessageMapping("/villages/{id}/lobby/presence/join") public void join() {}
                    }
                    """);
            sources.put("village/controller/MethodOnlyMvc.java", """
                    @org.springframework.stereotype.Controller
                    public class MethodOnlyMvc {
                      @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @RequestMapping("/x") public void x() {}
                    }
                    """);

            Result result = analyze(sources, scope);

            assertThat(result.missingClosure()).containsExactlyInAnyOrder(
                    "village/controller/LobbyLike.java", "village/controller/MethodOnlyMvc.java");
            assertThat(result.outOfScopeMvcControllers()).containsExactlyInAnyOrder(
                    "village/controller/LobbyLike.java", "village/controller/MethodOnlyMvc.java");
            assertThat(result.outOfScopeControllers()).as("(d)(e) の件数は @RestController だけ").isEmpty();
        }

        @Test
        @DisplayName("(g) 陽性: クラス単位の閉鎖キーを持つ素の @Controller・STOMP 専用 @Controller・@ControllerAdvice は違反にならない")
        void g_陽性() {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("village/controller/Closed.java", """
                    @Controller
                    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                    public class Closed { @GetMapping("/a") @ResponseBody public Object get() { return null; } }
                    """);
            sources.put("village/controller/StompOnly.java", """
                    @Controller
                    public class StompOnly { @MessageMapping("/villages/{id}/x") public void x() {} }
                    """);
            sources.put("village/controller/Advice.java", """
                    @ControllerAdvice
                    public class Advice { @ExceptionHandler public Object h(Exception e) { return null; } }
                    """);
            sources.put("chat/controller/InScopeStomp.java", """
                    @Controller public class InScopeStomp { @GetMapping("/b") public void b() {} }
                    """);

            Result result = analyze(sources, new ScopeIn(Set.of("chat"), Set.of()));

            assertThat(result.missingClosure()).isEmpty();
            assertThat(result.outOfScopeMvcControllers()).containsExactly("village/controller/Closed.java");
        }
    }

    // =====================================================================
    // 判定ロジック（実ファイル・合成入力で共通）
    // =====================================================================

    /**
     * @param methodClosures メソッド単位の閉鎖を許す範囲内のメソッド（{@code パス#メソッド名}。
     *                       {@code scope-in-method-closures.txt}）
     */
    record ScopeIn(Set<String> packages, Set<String> controllerExceptions, Set<String> methodClosures) {
        ScopeIn(Set<String> packages, Set<String> controllerExceptions) {
            this(packages, controllerExceptions, Set.of());
        }
    }

    record Result(Set<String> outOfScopeControllers,
                  Set<String> outOfScopeMvcControllers,
                  Set<String> inScopeControllers,
                  List<String> missingClosure,
                  List<String> inScopeUsingClosure,
                  List<String> invalidExceptions,
                  List<String> invalidMethodClosures) {
    }

    /**
     * @param sources {@code com/mannschaft/app/} からの相対パス（{@code /} 区切り）→ ソース本文
     */
    static Result analyze(Map<String, String> sources, ScopeIn scope) {
        Set<String> outOfScope = new LinkedHashSet<>();
        Set<String> outOfScopeMvc = new LinkedHashSet<>();
        Set<String> inScope = new LinkedHashSet<>();
        List<String> missing = new ArrayList<>();
        List<String> inScopeUsing = new ArrayList<>();
        List<String> invalidExceptions = new ArrayList<>();

        for (Map.Entry<String, String> e : new TreeMap<>(sources).entrySet()) {
            String rel = e.getKey();
            String masked = maskCommentsOnly(e.getValue());
            String header = classHeader(masked);
            boolean controller = REST_CONTROLLER.matcher(header).find();
            boolean inScopeFile = scope.packages().contains(topLevelPackage(rel))
                    || scope.controllerExceptions().contains(rel);

            if (inScopeFile) {
                if (controller) {
                    inScope.add(rel);
                }
                if (anyRequireFeatureContains(masked, CLOSURE_KEY)
                        && (anyRequireFeatureContains(header, CLOSURE_KEY)
                            || !closedMethods(masked, header.length()).equals(declaredClosedMethods(scope, rel)))) {
                    inScopeUsing.add(rel);
                }
                continue;
            }
            boolean mvcController = !controller
                    && MVC_CONTROLLER.matcher(header).find()
                    && REQUEST_MAPPING_FAMILY.matcher(masked).find();
            if (!controller && !mvcController) {
                continue;
            }
            if (controller) {
                outOfScope.add(rel);
            } else {
                outOfScopeMvc.add(rel);
            }
            if (!anyRequireFeatureContains(header, CLOSURE_KEY)) {
                missing.add(rel);
            }
        }

        for (String exception : new TreeSet<>(scope.controllerExceptions())) {
            String source = sources.get(exception);
            boolean valid = source != null
                    && REST_CONTROLLER.matcher(classHeader(maskCommentsOnly(source))).find()
                    && !scope.packages().contains(topLevelPackage(exception));
            if (!valid) {
                invalidExceptions.add(exception);
            }
        }
        List<String> invalidMethodClosures = new ArrayList<>();
        for (String entry : new TreeSet<>(scope.methodClosures())) {
            int hash = entry.indexOf('#');
            String file = hash < 0 ? entry : entry.substring(0, hash);
            String method = hash < 0 ? "" : entry.substring(hash + 1);
            String source = sources.get(file);
            boolean inScopeFile = scope.packages().contains(topLevelPackage(file))
                    || scope.controllerExceptions().contains(file);
            boolean valid = source != null && inScopeFile && !method.isEmpty();
            if (valid) {
                String masked = maskCommentsOnly(source);
                valid = closedMethods(masked, classHeader(masked).length()).contains(method);
            }
            if (!valid) {
                invalidMethodClosures.add(entry);
            }
        }
        return new Result(outOfScope, outOfScopeMvc, inScope, missing, inScopeUsing, invalidExceptions,
                invalidMethodClosures);
    }

    /** 注釈（括弧の入れ子 1 段まで）。メソッド名を探す前に取り除く。 */
    private static final Pattern ANNOTATION_USE =
            Pattern.compile("@[\\w.]+(?:\\s*\\((?:[^()]|\\([^()]*\\))*\\))?");
    private static final Pattern METHOD_NAME = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*\\(");

    /**
     * クラス本体（{@code bodyStart} 以降）で、閉鎖キーを含むメソッド単位の {@code @RequireFeature} が付いたメソッド名の集合。
     * 注釈の直後から最初の <code>{</code>・<code>;</code> までを宣言とみなし、注釈を除いて最初の {@code 名前(} を
     * メソッド名とする。
     */
    static Set<String> closedMethods(String masked, int bodyStart) {
        Set<String> names = new TreeSet<>();
        Matcher m = REQUIRE_FEATURE.matcher(masked);
        m.region(bodyStart, masked.length());
        while (m.find()) {
            Matcher lit = STRING_LITERAL.matcher(m.group(1));
            boolean closure = false;
            while (lit.find()) {
                closure |= CLOSURE_KEY.equals(lit.group(1));
            }
            if (!closure) {
                continue;
            }
            String rest = ANNOTATION_USE.matcher(masked.substring(m.end())).replaceAll(" ");
            int end = rest.length();
            for (char c : new char[]{'{', ';'}) {
                int i = rest.indexOf(c);
                if (i >= 0) {
                    end = Math.min(end, i);
                }
            }
            Matcher name = METHOD_NAME.matcher(rest.substring(0, end));
            if (name.find()) {
                names.add(name.group(1));
            }
        }
        return names;
    }

    private static Set<String> declaredClosedMethods(ScopeIn scope, String rel) {
        Set<String> names = new TreeSet<>();
        for (String entry : scope.methodClosures()) {
            if (entry.startsWith(rel + "#")) {
                names.add(entry.substring(rel.length() + 1));
            }
        }
        return names;
    }

    /**
     * 最初のトップレベル型宣言より前（＝クラス注釈の領域）を返す。
     * 型宣言の位置は文字列リテラルも伏せた版で探す（注釈の説明文に "class Foo" 等があっても誤って切らない）。
     * 両マスクは長さ・位置を保つので、同じ添字で切り出せる。
     */
    private static String classHeader(String commentMasked) {
        Matcher m = TYPE_DECLARATION.matcher(maskCommentsAndLiterals(commentMasked));
        return m.find() ? commentMasked.substring(0, m.start()) : commentMasked;
    }

    private static boolean anyRequireFeatureContains(String text, String key) {
        Matcher m = REQUIRE_FEATURE.matcher(text);
        while (m.find()) {
            Matcher lit = STRING_LITERAL.matcher(m.group(1));
            while (lit.find()) {
                if (key.equals(lit.group(1))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String topLevelPackage(String rel) {
        int slash = rel.indexOf('/');
        return slash < 0 ? "" : rel.substring(0, slash);
    }

    static ScopeIn parseScopeIn(String text) {
        Set<String> packages = new LinkedHashSet<>();
        Set<String> exceptions = new LinkedHashSet<>();
        for (String raw : text.split("\\R")) {
            int hash = raw.indexOf('#');
            String line = (hash >= 0 ? raw.substring(0, hash) : raw).strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.contains("/")) {
                exceptions.add(line);
            } else {
                packages.add(line);
            }
        }
        return new ScopeIn(packages, exceptions);
    }

    /** {@code scope-in-method-closures.txt} を読む（1 行 1 要素 {@code パス#メソッド名}。# で始まる行はコメント）。 */
    static Set<String> parseMethodClosures(String text) {
        Set<String> entries = new LinkedHashSet<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.startsWith("#") || line.isEmpty()) {
                continue;
            }
            int space = line.indexOf(' ');
            entries.add(space < 0 ? line : line.substring(0, space));
        }
        return entries;
    }

    // =====================================================================
    // 実ファイルの読み込み
    // =====================================================================

    private static ScopeIn readScopeIn() {
        Path path = resolve(SCOPE_IN);
        assertThat(path).as("範囲内パッケージ一覧の正本 %s が存在する", SCOPE_IN).exists();
        Path methodClosures = resolve(METHOD_CLOSURES);
        assertThat(methodClosures).as("メソッド単位の閉鎖の一覧 %s が存在する", METHOD_CLOSURES).exists();
        try {
            ScopeIn scopeIn = parseScopeIn(Files.readString(path, StandardCharsets.UTF_8));
            return new ScopeIn(scopeIn.packages(), scopeIn.controllerExceptions(),
                    parseMethodClosures(Files.readString(methodClosures, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, String> readSources() {
        Path root = resolve(APP_ROOT);
        Map<String, String> sources = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        try {
                            sources.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return sources;
    }

    /** リポジトリルート基準のパスを、Gradle の作業ディレクトリ（backend/）からでもルートからでも解決する。 */
    private static Path resolve(Path fromRepoRoot) {
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        // 見つからなければ backend/ 基準の候補を返す（呼び出し側の exists 検査で明示的に落とす）
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }
}
