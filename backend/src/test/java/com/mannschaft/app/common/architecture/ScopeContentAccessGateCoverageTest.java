package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.fixtures.scopegate.ScopeGateCompliantCaller;
import com.mannschaft.app.common.architecture.fixtures.scopegate.ScopeGateRogueReader;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-01: 共通の門の番人（ラチェット方式。F00 §20.5.1 / §20.6・AC-0159-25 の骨組み）。
 *
 * <h2>何を禁じるか</h2>
 * <p>本番コードから {@code AccessControlService#checkMembership} / {@code #isMember}（および同名ラッパ
 * {@code ActivityScopeAccessGuard}・{@code BulletinAccessGuard}・{@code MembershipQueryCache}）を直接呼ぶこと。
 * 読み取りは共通の門 {@code ScopeContentAccessGate} の {@code checkScopeContentAccess} 系、中身を返さない書き込みは同じく {@code checkMembershipForWrite} に
 * 書き分け、呼び出し箇所の意図（読み取りか書き込みか）を機械的に分類できるようにする。</p>
 *
 * <h2>台帳（凍結ストアは使わない）</h2>
 * <ul>
 *   <li>{@code scope_content_gate/pending_direct_calls.txt} — 未移行リスト。締め PR-Z で空にした（行も {@code ## <package>}
 *       見出しも無い）。行または見出しを足すと赤（ラチェットの終点）。</li>
 *   <li>{@code scope_content_gate/exempt_direct_calls.txt} — 対象外（§20.5.2 の「対象外」行）。{@code FQCN<TAB>理由}。理由空欄は赤。</li>
 * </ul>
 * <p>ArchUnit の {@code FreezingArchRule}（{@code archunit_store}）は使わない（並行マージ・{@code --tests} 絞り込み・
 * CI シャード間汚染の既知の罠を避けるため）。本テストはファイルを読むだけで書き換えない。</p>
 *
 * <h2>判定（ラチェット）</h2>
 * <ol>
 *   <li>対象外に無い直呼び → 赤（再増殖の防止。未移行リストは PR-Z で空にしたので許容しない）。</li>
 *   <li>未移行リストに行・見出しがある → 赤（空でなければ赤）。</li>
 *   <li>対象外にあるのに直呼びしていないクラス・理由空欄 → 赤。</li>
 * </ol>
 */
@DisplayName("CMP-261124-0159 共通の門の番人（直呼び禁止のラチェット）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class ScopeContentAccessGateCoverageTest {

    static final String ROOT = "com.mannschaft.app.";

    /** 直呼びを禁じる呼び出し先（所有クラス）。 */
    static final Set<String> TARGET_OWNERS = Set.of(
            "com.mannschaft.app.common.AccessControlService",
            "com.mannschaft.app.role.service.DefaultAccessControlService",
            "com.mannschaft.app.activity.service.ActivityScopeAccessGuard",
            "com.mannschaft.app.bulletin.service.BulletinAccessGuard",
            "com.mannschaft.app.common.visibility.MembershipQueryCache");

    /** 直呼びを禁じるメソッド名。 */
    static final Set<String> TARGET_METHODS = Set.of("checkMembership", "isMember");

    static final Path DIR = Paths.get("src", "test", "resources", "scope_content_gate");
    static final Path PENDING = DIR.resolve("pending_direct_calls.txt");
    static final Path EXEMPT = DIR.resolve("exempt_direct_calls.txt");

    // ───────── 本番 ─────────

    @Test
    @DisplayName("走査そのものが機能している（移行で減らない対象外の既知の直呼びが、本番の走査で検出される）")
    void 走査が機能している() {
        // 件数の下限は移行で減るので置かない。対象外（恒久）の呼び出し元は、走査が生きていれば必ず検出される。
        Map<String, String> exempt = readExempt(EXEMPT);
        assertThat(exempt).as("対象外（走査の健全性の基準。空にしてはならない）").isNotEmpty();
        Set<String> callers = new TreeSet<>();
        for (String key : directCalls(ProductionClasses.get())) {
            callers.add(key.substring(0, key.indexOf('#')));
        }
        assertThat(callers).as("対象外の既知の直呼びが全て検出されること（走査が壊れて 0 件になっていない）")
                .containsAll(exempt.keySet());
    }

    @Test
    @DisplayName("対象外に無い直呼びが無い（新規の checkMembership / isMember 直呼びは門か checkMembershipForWrite に書き分ける）")
    void リスト外の直呼びが無い() {
        Map<String, String> exempt = readExempt(EXEMPT);
        Set<String> violations = newViolations(directCalls(ProductionClasses.get()), Set.of(), exempt.keySet());
        assertThat(violations)
                .as("対象外に無い直呼び。読み取りは ScopeContentAccessGate#checkScopeContentAccess 系、"
                        + "中身を返さない書き込みは ScopeContentAccessGate#checkMembershipForWrite へ書き分けること（F00 §20.5.1）")
                .isEmpty();
    }

    @Test
    @DisplayName("PR-Z: 未移行リストは空（行も見出しも無い。空でなければ赤）")
    void 未移行リストは空() {
        assertThat(pendingResidue(readLines(PENDING)))
                .as("未移行リストの行・見出し（締め PR-Z で空にした。直呼びは門か書き込み用の別名へ書き分けるか、理由付きで対象外へ）")
                .isEmpty();
    }

    @Test
    @DisplayName("対象外は理由付きで、実際に直呼びしているクラスだけ（陳腐な対象外行が無い）")
    void 対象外の書式と陳腐行() {
        Map<String, String> exempt = readExempt(EXEMPT);
        assertThat(exempt).as("対象外").isNotEmpty();
        assertThat(exempt.entrySet().stream().filter(e -> e.getValue().isBlank()).map(Map.Entry::getKey).toList())
                .as("理由が空欄の対象外行").isEmpty();
        Set<String> callers = new TreeSet<>();
        for (String key : directCalls(ProductionClasses.get())) {
            callers.add(key.substring(0, key.indexOf('#')));
        }
        assertThat(exempt.keySet().stream().filter(c -> !callers.contains(c)).toList())
                .as("直呼びしていない対象外行（削除すること）").isEmpty();
    }

    // ───────── 自己検査（番人が本当に赤くなること） ─────────

    @Nested
    @DisplayName("自己検査")
    class SelfCheck {

        private final JavaClasses fixtures = new ClassFileImporter()
                .importClasses(ScopeGateRogueReader.class, ScopeGateCompliantCaller.class);

        @Test
        @DisplayName("直呼びを足すと赤（ラムダ内の呼び出しも外側のメソッドとして検出し、門・書き込み用は検出しない）")
        void 直呼びを足すと赤() {
            Set<String> calls = directCalls(fixtures);
            String rogue = ScopeGateRogueReader.class.getName();
            assertThat(calls).containsExactlyInAnyOrder(rogue + "#list", rogue + "#peek");
            assertThat(newViolations(calls, Set.of(), Set.of())).hasSize(2);
            assertThat(newViolations(calls, Set.of(rogue + "#list"), Set.of())).containsExactly(rogue + "#peek");
            assertThat(newViolations(calls, Set.of(), Set.of(rogue))).isEmpty();
        }

        @Test
        @DisplayName("PR-Z: 未移行リストに行か見出しを足すと赤（コメントと空行だけなら緑）")
        void 未移行リストに足すと赤() {
            assertThat(pendingResidue(List.of("# コメント", ""))).isEmpty();
            assertThat(pendingResidue(List.of("## bulletin"))).containsExactly("## bulletin");
            assertThat(pendingResidue(List.of("# コメント", "com.mannschaft.app.bulletin.service.X#y")))
                    .containsExactly("com.mannschaft.app.bulletin.service.X#y");
        }
    }

    // ───────── 判定ロジック（自己検査と本番で共用） ─────────

    /** 直呼びの一覧（{@code 最上位クラスFQCN#メソッド}。ラムダはその外側のメソッド名に正規化する）。 */
    static Set<String> directCalls(JavaClasses classes) {
        Set<String> keys = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                String owner = call.getTargetOwner().getName();
                if (!TARGET_OWNERS.contains(owner) || !TARGET_METHODS.contains(call.getName())) {
                    continue;
                }
                keys.add(keyOf(call.getOrigin()));
            }
        }
        return keys;
    }

    static String keyOf(JavaCodeUnit origin) {
        String ownerName = origin.getOwner().getName();
        int nested = ownerName.indexOf('$');
        String topLevel = nested < 0 ? ownerName : ownerName.substring(0, nested);
        String method = origin.getName();
        if (method.startsWith("lambda$")) {
            String[] parts = method.split("\\$");
            method = parts.length > 1 ? parts[1] : method;
        }
        String prefix = nested < 0 ? "" : ownerName.substring(nested + 1) + ".";
        return topLevel + "#" + prefix + method;
    }

    static String packageOf(String key) {
        String rest = key.startsWith(ROOT) ? key.substring(ROOT.length()) : key;
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    static Set<String> newViolations(Set<String> calls, Set<String> pending, Set<String> exemptClasses) {
        Set<String> result = new TreeSet<>();
        for (String key : calls) {
            if (pending.contains(key) || exemptClasses.contains(key.substring(0, key.indexOf('#')))) {
                continue;
            }
            result.add(key);
        }
        return result;
    }

    /** 未移行リストに残った行・見出し（コメント {@code # } と空行以外の全行）。 */
    static List<String> pendingResidue(List<String> lines) {
        return lines.stream().map(String::strip)
                .filter(line -> !line.isEmpty() && (!line.startsWith("#") || line.startsWith("## ")))
                .toList();
    }

    static Map<String, String> readExempt(Path file) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String raw : readLines(file)) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int tab = line.indexOf('\t');
            String fqcn = tab < 0 ? line : line.substring(0, tab).strip();
            String reason = tab < 0 ? "" : line.substring(tab + 1).strip();
            result.put(fqcn, reason);
        }
        return result;
    }

    static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
