package com.mannschaft.app.search;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A4-7 T14）: グローバル検索の種別 {@link SearchType} の範囲外の印の番人。
 *
 * <p>範囲外が閉じている間、範囲外の機能に属する種別は検索の結果・件数・サジェスト・種別一覧（{@code typeCounts} のキー）
 * から外す（{@code GlobalSearchQueryService}）。外すかどうかの判定は {@link SearchType#isExtendedScope()} の 1 か所に寄せ、
 * Contributor ごとには書かない。本テストは、その印が範囲の正本 {@code docs/features/early_release/scope-in.txt} と
 * 食い違わないことを固定する。</p>
 *
 * <ul>
 *   <li>本番の {@link SearchContributor} 実装をクラスパスから全件拾い、実装クラスの属するパッケージ
 *       （{@code com.mannschaft.app.<pkg>}）が範囲外なら、その担当種別は範囲外の印を持つ（逆も同じ）。
 *       範囲外のパッケージに Contributor を足して印を付け忘れると赤になる。</li>
 *   <li>全種別に Contributor が 1 つずつあり、印の付いた種別は固定の一覧（FILE＝filesharing）と一致する。</li>
 * </ul>
 */
@DisplayName("陣 A4-7 T14: SearchType の範囲外の印と scope-in.txt の照合")
class SearchTypeExtendedScopeTest {

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final String APP_PACKAGE = "com.mannschaft.app";

    /** 範囲外の種別（filesharing の共有ファイル）。増減は本テストの更新を要する（黙って範囲が動かないように）。 */
    private static final Set<SearchType> EXPECTED_EXTENDED = EnumSet.of(SearchType.FILE);

    @Test
    @DisplayName("範囲外の印は固定の一覧（FILE）と一致する")
    void 範囲外の印は固定の一覧と一致する() {
        Set<SearchType> marked = Arrays.stream(SearchType.values())
                .filter(SearchType::isExtendedScope)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(SearchType.class)));
        assertThat(marked).containsExactlyInAnyOrderElementsOf(EXPECTED_EXTENDED);
    }

    @Test
    @DisplayName("全 Contributor の所属パッケージの範囲内外が、担当種別の印と一致する（全種別に 1 つずつ）")
    void Contributorのパッケージと印が一致する() throws Exception {
        Set<String> scopeIn = readScopeInPackages();
        Map<SearchType, String> packageByType = new EnumMap<>(SearchType.class);
        for (Class<?> contributorClass : contributorClasses()) {
            SearchContributor contributor =
                    (SearchContributor) Mockito.mock(contributorClass, Mockito.CALLS_REAL_METHODS);
            SearchType type = contributor.type();
            String pkg = topLevelPackage(contributorClass);
            String previous = packageByType.put(type, pkg);
            assertThat(previous).as("種別 %s の Contributor は 1 つだけ（%s）", type, contributorClass.getName()).isNull();
            assertThat(type.isExtendedScope())
                    .as("%s（パッケージ %s は scope-in.txt の%s）の担当種別 %s の範囲外の印",
                            contributorClass.getSimpleName(), pkg, scopeIn.contains(pkg) ? "範囲内" : "範囲外", type)
                    .isEqualTo(!scopeIn.contains(pkg));
        }
        assertThat(packageByType.keySet()).as("全種別に Contributor がある")
                .containsExactlyInAnyOrder(SearchType.values());
    }

    @Test
    @DisplayName("isAvailable: 範囲外は開いているときだけ、範囲内は常に true")
    void isAvailableは開閉に従う() {
        for (SearchType type : SearchType.values()) {
            assertThat(type.isAvailable(true)).as("%s（開）", type).isTrue();
            assertThat(type.isAvailable(false)).as("%s（閉）", type).isEqualTo(!EXPECTED_EXTENDED.contains(type));
        }
    }

    private static List<Class<?>> contributorClasses() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(SearchContributor.class));
        List<Class<?>> classes = new java.util.ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(APP_PACKAGE)) {
            Class<?> cls = Class.forName(definition.getBeanClassName());
            // テスト側の差し替え実装（試験用の故障 Contributor 等）は本番の範囲照合の対象にしない
            if (cls.getProtectionDomain().getCodeSource().getLocation().getPath().contains("/test")) {
                continue;
            }
            classes.add(cls);
        }
        assertThat(classes).as("本番の SearchContributor 実装が見つかる").isNotEmpty();
        return classes;
    }

    /** {@code com.mannschaft.app.<pkg>.…} の {@code <pkg>}。 */
    private static String topLevelPackage(Class<?> cls) {
        String rest = cls.getPackageName().substring(APP_PACKAGE.length() + 1);
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static Set<String> readScopeInPackages() {
        Path path = resolve(SCOPE_IN);
        assertThat(path).exists();
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.contains("/"))
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** リポジトリルート基準のパスを、Gradle の作業ディレクトリ（backend/）からでもルートからでも解決する。 */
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
