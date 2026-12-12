package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.security.CapabilityUrlPaths;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: URL パスにトークンを載せる FE ページが、{@link CapabilityUrlPaths} のルート表から漏れていないこと
 * （CMP-261212-1303 AC-8）。
 *
 * <h2>なぜ必要か</h2>
 * <p>CSP 違反レポートの document-uri / blocked-uri は、ブラウザが文書の現在 URL をそのまま送る。
 * パスに capability（招待・共有・プレビューのトークン）を載せるページを FE に足したのに表へ足し忘れると、
 * 平文トークンが csp_reports と INFO ログへ黙って残る。保険（高エントロピーのセグメントを伏せる）は
 * 短いトークンや小文字だけのトークンを拾えないので、表の網羅は本番人で CI に固定する。</p>
 *
 * <h2>判定方法</h2>
 * <ol>
 *   <li>{@code frontend/app/pages} のページファイルからルートを復元する</li>
 *   <li>パラメータ名に token / secret / code / key / hash / signature を含む動的セグメントごとに、
 *       そこまでの接頭辞を表の形（静的セグメントは小文字、トークン系は {@code {token}}、
 *       その他の動的セグメントは {@code *}）にしたものが表にあること</li>
 *   <li>表の各ルートが FE に実在すること（陳腐化の検出）</li>
 * </ol>
 * <p>FE が見つからないときは skip せず赤にする（{@link FeatureGatePageCoverageGuardTest} と同じ解決方法）。
 * トークンを {@code [id]}・{@code [slug]} の名前で受けるページは拾えないので、
 * トークンのパラメータは {@code [token]} と名付ける規約で補う（docs/security/03 §4.1）。</p>
 */
@DisplayName("番人: トークンを URL パスに載せる FE ページが CapabilityUrlPaths の表にあること")
class CapabilityPageRouteCoverageGuardTest {

    private static final Path PAGES_DIR = Paths.get("frontend", "app", "pages");

    private static final Pattern DYNAMIC_SEGMENT = Pattern.compile("^\\[{1,2}(?:\\.\\.\\.)?([A-Za-z0-9_]+)]{1,2}$");
    private static final Pattern PARTIAL_PARAM = Pattern.compile("\\[{1,2}(?:\\.\\.\\.)?([A-Za-z0-9_]+)]{1,2}");
    private static final List<String> TOKEN_NAME_KEYWORDS =
            List.of("token", "secret", "code", "key", "hash", "signature");
    private static final Pattern PAGE_FILE = Pattern.compile(".*\\.(vue|ts|tsx|js|jsx|mjs)$");
    private static final Pattern TEST_FILE = Pattern.compile(".*\\.(spec|test)\\.[a-z]+$");

    @Test
    @DisplayName("実際の FE pages のトークン系ルートがすべて表にあり、表の各ルートが FE に実在する")
    void 実FEのトークン系ルートが表と一致する() throws IOException {
        Path pagesDir = FeatureGateRouteMapGuardTest.resolveFromRepoRoot(PAGES_DIR);
        assertThat(Files.isDirectory(pagesDir))
                .as("FE ページディレクトリが見つからない: " + pagesDir.toAbsolutePath()
                        + "（CWD=" + Paths.get("").toAbsolutePath() + "）")
                .isTrue();

        List<String> violations = violations(pagesDir, CapabilityUrlPaths.routeTemplates());

        assertThat(violations)
                .as("CapabilityUrlPaths のルート表と FE pages が食い違っている。"
                        + "トークンを URL パスに載せるページを足したら CapabilityUrlPaths の表にも足すこと:\n  "
                        + String.join("\n  ", violations))
                .isEmpty();
    }

    @Test
    @DisplayName("番人が効くこと: 表に無い [token] ページを 1 つ足すと赤になる（合成ディレクトリ）")
    void 表に無いトークンページを足すと赤になる(@TempDir Path pagesDir) throws IOException {
        touch(pagesDir.resolve("shared/[token].vue"));
        touch(pagesDir.resolve("teams/[slug]/index.vue"));
        List<String> table = List.of("/shared/{token}");
        assertThat(violations(pagesDir, table)).as("表と一致していれば緑").isEmpty();

        touch(pagesDir.resolve("foo/[token].vue"));
        assertThat(violations(pagesDir, table))
                .singleElement().asString().contains("/foo/{token}", "foo/[token].vue");
    }

    @Test
    @DisplayName("番人が効くこと: ディレクトリ型・catch-all・他の名前・途中の動的セグメント・部分パラメータも拾う")
    void 色々な形のトークンページを拾う(@TempDir Path pagesDir) throws IOException {
        touch(pagesDir.resolve("teams/[slug]/preview/[previewToken]/index.vue"));
        touch(pagesDir.resolve("a/[...secretCode].vue"));
        touch(pagesDir.resolve("b/[[apiKey]].vue"));
        touch(pagesDir.resolve("c/[signature]/[id].vue"));
        touch(pagesDir.resolve("d/[TOKEN].vue"));
        touch(pagesDir.resolve("e/[token].spec.ts"));
        touch(pagesDir.resolve("f/[id].vue"));
        touch(pagesDir.resolve("g/invite-[token].vue"));
        touch(pagesDir.resolve("h/page-[id].vue"));

        assertThat(violations(pagesDir, List.of())).containsExactlyInAnyOrder(
                "表に無い: /teams/*/preview/{token}（teams/[slug]/preview/[previewToken]/index.vue）",
                "表に無い: /a/{token}（a/[...secretCode].vue）",
                "表に無い: /b/{token}（b/[[apiKey]].vue）",
                "表に無い: /c/{token}（c/[signature]/[id].vue）",
                "表に無い: /d/{token}（d/[TOKEN].vue）",
                "部分パラメータのトークンは表で伏せられない（[token] だけのセグメントにする）: g/invite-[token].vue");
    }

    @Test
    @DisplayName("番人が効くこと: FE に実在しない表のルートは陳腐化として赤になる")
    void 実在しない表のルートは赤になる(@TempDir Path pagesDir) throws IOException {
        touch(pagesDir.resolve("shared/[token].vue"));

        assertThat(violations(pagesDir, List.of("/shared/{token}", "/gone/{token}")))
                .containsExactly("FE に実在しない: /gone/{token}");
    }

    /** pagesDir と表を突き合わせ、違反を返す。 */
    static List<String> violations(Path pagesDir, List<String> table) throws IOException {
        Set<String> required = new TreeSet<>();
        List<String> violations = new ArrayList<>();
        List<Path> pages;
        try (Stream<Path> walk = Files.walk(pagesDir)) {
            pages = walk.filter(Files::isRegularFile)
                    .filter(p -> PAGE_FILE.matcher(p.getFileName().toString()).matches())
                    .filter(p -> !TEST_FILE.matcher(p.getFileName().toString()).matches())
                    .sorted()
                    .toList();
        }
        for (Path page : pages) {
            String relative = pagesDir.relativize(page).toString().replace('\\', '/');
            String withoutExt = relative.substring(0, relative.lastIndexOf('.'));
            String[] segments = withoutExt.split("/");
            StringBuilder template = new StringBuilder();
            for (String segment : segments) {
                if (segment.equals("index")) {
                    continue;
                }
                Matcher dynamic = DYNAMIC_SEGMENT.matcher(segment);
                if (!dynamic.matches()) {
                    if (segment.indexOf('[') < 0) {
                        template.append('/').append(segment.toLowerCase(Locale.ROOT));
                        continue;
                    }
                    // abc-[token] のような部分パラメータは表（セグメント単位）で表せないので、トークン系なら赤にする
                    Matcher partial = PARTIAL_PARAM.matcher(segment);
                    while (partial.find()) {
                        if (isTokenName(partial.group(1))) {
                            violations.add("部分パラメータのトークンは表で伏せられない（[token] だけのセグメントにする）: "
                                    + relative);
                        }
                    }
                    template.append("/*");
                    continue;
                }
                if (!isTokenName(dynamic.group(1))) {
                    template.append("/*");
                    continue;
                }
                template.append('/').append(CapabilityUrlPaths.TOKEN_PLACEHOLDER);
                String route = template.toString();
                required.add(route);
                if (!table.contains(route)) {
                    violations.add("表に無い: " + route + "（" + relative + "）");
                }
            }
        }
        for (String route : table) {
            if (!required.contains(route)) {
                violations.add("FE に実在しない: " + route);
            }
        }
        return violations;
    }

    private static boolean isTokenName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return TOKEN_NAME_KEYWORDS.stream().anyMatch(lower::contains);
    }

    private static void touch(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "<template><div /></template>\n");
    }
}
