package com.mannschaft.app.template;

import com.mannschaft.app.common.featuregate.ExtendedScopeView.Mode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 試練（陣 A4-7 T1・S1）: モジュールの分類表 {@link ModuleExtendedScope} を、範囲の正本
 * {@code docs/features/early_release/scope-in.txt} と照合する。
 *
 * <ul>
 *   <li>範囲内の slug が指すパッケージは scope-in.txt の範囲内パッケージで、実在する。</li>
 *   <li>範囲外の slug が指すパッケージは範囲内パッケージではない（例外は {@link ModuleExtendedScope#OUT_OF_SCOPE_IN_SCOPE_PACKAGE}
 *       に理由付きで載せたものだけ）。</li>
 *   <li>閉鎖中は表に無い slug を出さない（fail-closed）。開放中はすべて出す。</li>
 * </ul>
 */
@DisplayName("モジュールの範囲内・範囲外の分類表（A4-7 T1 / S1）")
class ModuleExtendedScopeTest {

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final Path APP_ROOT = Paths.get("backend/src/main/java/com/mannschaft/app");

    @Test
    @DisplayName("範囲内の slug のパッケージは scope-in.txt の範囲内パッケージで、実在する")
    void 範囲内のslugは範囲内パッケージを指す() throws IOException {
        Set<String> scopeIn = scopeInPackages();
        Map<String, String> wrong = new TreeMap<>();
        ModuleExtendedScope.IN_SCOPE.forEach((slug, pkg) -> {
            if (!scopeIn.contains(pkg) || !Files.isDirectory(resolve(APP_ROOT.resolve(pkg)))) {
                wrong.put(slug, pkg);
            }
        });
        assertThat(wrong).as("範囲内パッケージでない、または実在しないパッケージを指す範囲内の slug").isEmpty();
    }

    @Test
    @DisplayName("範囲外の slug のパッケージは範囲内パッケージではない（理由付きの例外を除く）。パッケージは実在する")
    void 範囲外のslugは範囲外パッケージを指す() throws IOException {
        Set<String> scopeIn = scopeInPackages();
        Map<String, String> wrong = new TreeMap<>();
        ModuleExtendedScope.OUT_OF_SCOPE.forEach((slug, pkg) -> {
            boolean exception = ModuleExtendedScope.OUT_OF_SCOPE_IN_SCOPE_PACKAGE.containsKey(slug);
            if (scopeIn.contains(pkg) != exception || !Files.isDirectory(resolve(APP_ROOT.resolve(pkg)))) {
                wrong.put(slug, pkg);
            }
        });
        assertThat(wrong).as("範囲内パッケージを指す範囲外の slug（例外に載せるか分類を直す）、または実在しないパッケージ").isEmpty();
        assertThat(ModuleExtendedScope.OUT_OF_SCOPE.keySet())
                .as("例外は範囲外の表にある slug だけ")
                .containsAll(ModuleExtendedScope.OUT_OF_SCOPE_IN_SCOPE_PACKAGE.keySet());
        assertThat(ModuleExtendedScope.OUT_OF_SCOPE_IN_SCOPE_PACKAGE.values()).as("例外には理由を書く")
                .allSatisfy(reason -> assertThat(reason).isNotBlank());
    }

    @Test
    @DisplayName("両方の表に載る slug は無い。social は範囲内、multilingual_content は範囲外（陣立て書 §2-2）")
    void 表は排他で既知の判断を含む() {
        Set<String> both = new HashSet<>(ModuleExtendedScope.IN_SCOPE.keySet());
        both.retainAll(ModuleExtendedScope.OUT_OF_SCOPE.keySet());
        assertThat(both).isEmpty();
        assertThat(ModuleExtendedScope.IN_SCOPE).containsKey("social");
        assertThat(ModuleExtendedScope.OUT_OF_SCOPE).containsKey("multilingual_content");
        // 範囲外の DEFAULT も表に載せる（閉鎖中は /modules の DEFAULT 合成からも外す）
        assertThat(ModuleExtendedScope.OUT_OF_SCOPE).containsKeys("file_sharing", "matching", "digital_seal");
    }

    @Test
    @DisplayName("閉鎖中は範囲内だけを出し、表に無い slug は出さない（fail-closed）。開放中はすべて出す")
    void 閉鎖中は範囲内だけ() {
        assertThat(ModuleExtendedScope.isVisible("social", Mode.CLOSED)).isTrue();
        assertThat(ModuleExtendedScope.isVisible("shift", Mode.CLOSED)).isFalse();
        assertThat(ModuleExtendedScope.isVisible("unknown-slug-a47t1", Mode.CLOSED)).isFalse();
        assertThat(ModuleExtendedScope.isVisible(null, Mode.CLOSED)).isFalse();
        assertThat(List.of("social", "shift", "unknown-slug-a47t1"))
                .allSatisfy(slug -> assertThat(ModuleExtendedScope.isVisible(slug, Mode.OPEN)).isTrue());
    }

    /** scope-in.txt の範囲内トップレベルパッケージ（{@code /} を含む Controller 単位の例外行は除く）。 */
    private static Set<String> scopeInPackages() throws IOException {
        return Files.readAllLines(resolve(SCOPE_IN)).stream()
                .map(line -> line.replaceAll("#.*$", "").trim())
                .filter(line -> !line.isEmpty() && !line.contains("/"))
                .collect(Collectors.toSet());
    }

    private static Path resolve(Path fromRepoRoot) {
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }
}
