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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人（CMP-261021-0661）: ページング取得（{@code Page} / {@code Slice} を返す Repository メソッド）の
 * 静的な並び順の末尾に、一意な二次キー {@code id} を置かせる。
 *
 * <h2>なぜこの番人が要るのか</h2>
 * <p>{@code ORDER BY created_at DESC LIMIT 20 OFFSET 20} のように並び替えキーが一意でないと、
 * 同値の行（CSV 取込などで同一秒に大量作成された行）の順序を MySQL は保証しない。
 * ページごとに別の順序で切り出されるため、ページ間で行が重複し、その分だけ別の行が欠落する
 * （発見時: チームの TODO・イベントを 3 ページ取ると 55 件が 49 件になった）。
 * 末尾に {@code id} を置けば並びが全順序になり、ページの切れ目が安定する。</p>
 *
 * <h2>検出対象（静的に並び順が読めるものだけ）</h2>
 * <ul>
 *   <li>{@code @Query} を持つメソッド: クエリ文字列の最後の {@code ORDER BY} の最後の項が
 *       {@code id}（{@code e.id DESC} / {@code id} など、別名修飾可）でなければ違反。</li>
 *   <li>{@code @Query} を持たない派生クエリ: 名前の {@code OrderBy} 以降の最後のプロパティが
 *       {@code Id}（{@code OrderByCreatedAtDescIdDesc} など。{@code UserIdAsc} は一意でないので不可）でなければ違反。</li>
 *   <li>並び順を {@code Pageable} の {@code Sort} に任せるメソッド（静的な並び順が無い）は対象外。
 *       それらは呼び出し側の {@code Sort} に二次キーを入れること（例: {@code TodoService#buildSort}）。
 *       本番の Sort 組み立ては静的に追えないため、本番の是正箇所ごとに単体テスト・IT で固定する。</li>
 * </ul>
 *
 * <h2>凍結リストの位置づけ【必読】</h2>
 * <ul>
 *   <li>本番施行時点の既存違反は {@code src/test/resources/paging_guard/paging_tie_breaker_freeze.txt} に凍結した
 *       （キーは {@code FQCN#メソッド×出現数}）。凍結を超える新規の違反は fail。新規の違反を凍結へ足して逃げることは禁止。</li>
 *   <li>是正で違反が減ったら、同じ PR で凍結行を消し（出現数を下げ）、{@link #FREEZE_TOTAL_CEILING} /
 *       {@link #FREEZE_KEY_CEILING} も同じ値へ下げる（実測と一致を要求する＝単調減少の強制）。</li>
 *   <li>id 以外の一意キー（自然キーなど）で全順序になっている場合も、本番施行時点では凍結に載っている。
 *       一意性を確認して是正の要否を判断し、id を足すか、凍結に理由を書いて残す。</li>
 * </ul>
 */
@DisplayName("番人: ページング取得の静的な並び順は一意な二次キー id で終わる（CMP-261021-0661）")
class PagingTieBreakerGuardTest {

    /** 凍結リストの総出現数（＝現在の負債量。凍結リストと一致必須）。 */
    static final int FREEZE_TOTAL_CEILING = 186; // CMP-261217-1435: 募集一覧の 2 件を是正（main の 188 から）

    /** 凍結リストのキー数（FQCN#メソッド。凍結リストと一致必須）。 */
    static final int FREEZE_KEY_CEILING = 186; // CMP-261217-1435: 募集一覧の 2 件を是正（main の 188 から）

    /** CMP-261021-0661 で是正したメソッド。凍結に載せず、違反 0 を要求する。 */
    static final List<String> FIXED = List.of(
            "com.mannschaft.app.event.repository.EventRepository#findByScopeTypeAndScopeIdOrderByCreatedAtDescIdDesc",
            "com.mannschaft.app.event.repository.EventRepository#findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDescIdDesc",
            "com.mannschaft.app.event.repository.EventRepository#findPublicByTeamId",
            "com.mannschaft.app.event.repository.EventRepository#findPublicByOrganizationId");

    private static final Path FREEZE_FILE =
            Paths.get("src", "test", "resources", "paging_guard", "paging_tie_breaker_freeze.txt");

    @Test
    @DisplayName("凍結を超える新規の違反は無い（減ったら凍結の更新を要求する）")
    void 二次キーの無いページング取得_凍結を超える新規は無い() throws IOException {
        Path root = sourceRoot();
        Scanner.Result result = Scanner.scanTree(root);
        Map<String, Integer> frozen = readFreezeList();

        // 走査経路の自己検証: 違反ゼロと「探せていない」を区別する。
        assertThat(result.judged())
                .as("Page / Slice を返す Repository メソッドの並び順を 1 件も判定できない（走査パスが壊れた可能性）")
                .isGreaterThan(100);

        List<String> grown = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Integer> e : result.violations().entrySet()) {
            int allowed = frozen.getOrDefault(e.getKey(), 0);
            if (e.getValue() > allowed) {
                grown.add(e.getKey() + "×" + e.getValue() + "（凍結 " + allowed + "）");
            }
        }
        for (Map.Entry<String, Integer> e : frozen.entrySet()) {
            int now = result.violations().getOrDefault(e.getKey(), 0);
            if (now < e.getValue()) {
                stale.add(e.getKey() + "×" + e.getValue() + " → 現在 " + now);
            }
        }

        assertThat(grown)
                .as("並び順の末尾に一意な二次キー id が無いページング取得を新たに検出した。"
                        + "ORDER BY の末尾に id を足すか（例: ORDER BY e.createdAt DESC, e.id DESC）、"
                        + "派生クエリ名を ...OrderByCreatedAtDescIdDesc にすること。凍結リスト %s への追記は禁止。%n%s",
                        FREEZE_FILE, String.join(System.lineSeparator(), grown))
                .isEmpty();
        assertThat(stale)
                .as("是正で違反が減った凍結行がある。%s の該当行を下げ（0 なら削除し）、"
                        + "FREEZE_TOTAL_CEILING / FREEZE_KEY_CEILING も同じ PR で下げること。%n%s",
                        FREEZE_FILE, String.join(System.lineSeparator(), stale))
                .isEmpty();
    }

    @Test
    @DisplayName("凍結リストの総出現数・キー数は上限定数と一致する（減らしたら定数も下げる）")
    void 凍結リストの総数とキー数_上限定数と一致する() throws IOException {
        Map<String, Integer> frozen = readFreezeList();
        int total = frozen.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(total).as("凍結リストの総出現数と FREEZE_TOTAL_CEILING").isEqualTo(FREEZE_TOTAL_CEILING);
        assertThat(frozen.size()).as("凍結リストのキー数と FREEZE_KEY_CEILING").isEqualTo(FREEZE_KEY_CEILING);
    }

    @Test
    @DisplayName("CMP-261021-0661 で是正したメソッドは凍結に無く、違反も 0（判定対象として実在する）")
    void 是正済みメソッド_凍結に無く違反も0() throws IOException {
        Scanner.Result result = Scanner.scanTree(sourceRoot());
        Map<String, Integer> frozen = readFreezeList();
        for (String key : FIXED) {
            assertThat(frozen).as("是正済みメソッドを凍結してはならない: " + key).doesNotContainKey(key);
            assertThat(result.violations()).as("是正済みメソッドに二次キーが無い: " + key).doesNotContainKey(key);
            assertThat(result.compliant()).as("是正済みメソッドが判定対象として見つからない: " + key).contains(key);
        }
    }

    // ────────────────────────────────────────────────────────────
    // 種付き検体（検出器そのものの red を示す）
    // ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("種付き検体: 検出器の判定")
    class Seeds {

        private static final String FQCN = "com.example.SeedRepository";

        private Scanner.Result scan(String body) {
            return Scanner.scanSource(FQCN, "package com.example;\n" + body);
        }

        @Test
        @DisplayName("派生クエリ: OrderByCreatedAtDesc は違反、OrderByCreatedAtDescIdDesc・OrderByIdAsc は適合")
        void 派生クエリの末尾プロパティで判定する() {
            Scanner.Result r = scan("""
                    interface SeedRepository {
                        Page<Foo> findByTeamIdOrderByCreatedAtDesc(Long teamId, Pageable pageable);
                        Page<Foo> findByTeamIdOrderByCreatedAtDescIdDesc(Long teamId, Pageable pageable);
                        Slice<Foo> findByTeamIdOrderByIdAsc(Long teamId, Pageable pageable);
                    }
                    """);
            assertThat(r.violations()).containsOnlyKeys(FQCN + "#findByTeamIdOrderByCreatedAtDesc");
            assertThat(r.compliant()).contains(FQCN + "#findByTeamIdOrderByCreatedAtDescIdDesc",
                    FQCN + "#findByTeamIdOrderByIdAsc");
        }

        @Test
        @DisplayName("派生クエリ: 末尾が UserIdAsc のように id 以外の *Id は一意でないので違反")
        void 末尾がid以外のIdプロパティは違反() {
            assertThat(scan("""
                    interface SeedRepository {
                        Page<Foo> findByTeamIdOrderByUserIdAsc(Long teamId, Pageable pageable);
                    }
                    """).violations()).containsOnlyKeys(FQCN + "#findByTeamIdOrderByUserIdAsc");
        }

        @Test
        @DisplayName("@Query（テキストブロック・連結文字列・nativeQuery）: 最後の ORDER BY の最後の項で判定する")
        void Queryの最後のORDER_BYで判定する() {
            Scanner.Result r = scan("""
                    interface SeedRepository {
                        @Query(\"""
                                SELECT f FROM Foo f
                                WHERE f.teamId = :teamId
                                ORDER BY f.createdAt DESC
                                \""")
                        Page<Foo> textBlockViolation(@Param("teamId") Long teamId, Pageable pageable);

                        @Query("SELECT f FROM Foo f WHERE f.teamId = :teamId "
                                + "ORDER BY f.createdAt DESC, f.id DESC")
                        Page<Foo> concatCompliant(@Param("teamId") Long teamId, Pageable pageable);

                        @Query(value = "SELECT * FROM foo WHERE team_id = :teamId ORDER BY created_at DESC, id",
                                countQuery = "SELECT COUNT(*) FROM foo WHERE team_id = :teamId",
                                nativeQuery = true)
                        Page<Foo> nativeCompliant(@Param("teamId") Long teamId, Pageable pageable);

                        @Query(countQuery = "SELECT COUNT(*) FROM foo f ORDER BY f.id",
                                value = "SELECT * FROM foo WHERE team_id = :teamId ORDER BY created_at DESC, user_id ASC",
                                nativeQuery = true)
                        Page<Foo> nativeViolation(@Param("teamId") Long teamId, Pageable pageable);
                    }
                    """);
            assertThat(r.violations()).containsOnlyKeys(FQCN + "#textBlockViolation", FQCN + "#nativeViolation");
            assertThat(r.compliant()).contains(FQCN + "#concatCompliant", FQCN + "#nativeCompliant");
        }

        @Test
        @DisplayName("静的な並び順が無いもの（Pageable の Sort 任せ）・List を返すもの・コメント内の宣言は対象外")
        void 判定対象外を拾わない() {
            Scanner.Result r = scan("""
                    interface SeedRepository {
                        Page<Foo> findByTeamId(Long teamId, Pageable pageable);
                        @Query("SELECT f FROM Foo f WHERE f.teamId = :teamId")
                        Page<Foo> queryWithoutOrder(@Param("teamId") Long teamId, Pageable pageable);
                        List<Foo> findByTeamIdOrderByCreatedAtDesc(Long teamId);
                        // Page<Foo> findByXOrderByCreatedAtDesc(Long x, Pageable pageable);
                    }
                    """);
            assertThat(r.violations()).isEmpty();
            assertThat(r.judged()).isZero();
        }

        @Test
        @DisplayName("前のメソッドの @Query を次のメソッドに持ち越さない")
        void 前のメソッドのQueryを持ち越さない() {
            Scanner.Result r = scan("""
                    interface SeedRepository {
                        @Query("SELECT f FROM Foo f ORDER BY f.createdAt DESC, f.id DESC")
                        Page<Foo> first(Pageable pageable);
                        Page<Foo> findByTeamIdOrderByCreatedAtDesc(Long teamId, Pageable pageable);
                    }
                    """);
            assertThat(r.violations()).containsOnlyKeys(FQCN + "#findByTeamIdOrderByCreatedAtDesc");
            assertThat(r.compliant()).contains(FQCN + "#first");
        }
    }

    // ────────────────────────────────────────────────────────────
    // 検出器
    // ────────────────────────────────────────────────────────────

    static final class Scanner {

        record Result(Map<String, Integer> violations, List<String> compliant) {
            int judged() {
                return violations.values().stream().mapToInt(Integer::intValue).sum() + compliant.size();
            }
        }

        private static final Pattern DECL = Pattern.compile("\\b(?:Page|Slice)\\s*<");
        private static final Pattern NAME = Pattern.compile("\\s+(\\w+)\\s*\\(");
        private static final Pattern QUERY = Pattern.compile("@Query\\s*\\(");
        private static final Pattern COUNT_QUERY = Pattern.compile("\\bcountQuery\\s*=");
        private static final Pattern NEXT_ATTRIBUTE = Pattern.compile(",\\s*\\w+\\s*=");
        private static final Pattern TEXT_BLOCK = Pattern.compile("\"\"\"(.*?)\"\"\"", Pattern.DOTALL);
        private static final Pattern STRING = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");
        private static final Pattern ORDER_BY = Pattern.compile("\\border\\s+by\\b", Pattern.CASE_INSENSITIVE);
        private static final Pattern TRAILING_CLAUSE =
                Pattern.compile("\\b(?:limit|offset|fetch)\\b", Pattern.CASE_INSENSITIVE);
        private static final Pattern NULLS = Pattern.compile("\\s+nulls\\s+(?:first|last)$", Pattern.CASE_INSENSITIVE);
        /** ORDER BY の最後の項が id（別名修飾・バッククォート・方向指定可）。 */
        private static final Pattern LAST_TERM_ID =
                Pattern.compile("^`?(?:\\w+\\.)?`?id`?(?:\\s+(?:asc|desc))?$", Pattern.CASE_INSENSITIVE);
        /** 派生クエリの OrderBy 以降が Id(Asc|Desc)? で終わり、その Id が独立したプロパティである。 */
        private static final Pattern DERIVED_LAST_ID = Pattern.compile("(?:^|Asc|Desc)Id(?:Asc|Desc)?$");

        static Result scanTree(Path root) {
            Map<String, Integer> violations = new TreeMap<>();
            List<String> compliant = new ArrayList<>();
            for (Path file : repositoryFiles(root)) {
                String src;
                try {
                    src = Files.readString(file, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                Result r = scanSource(toFqcn(root, file), src);
                r.violations().forEach((k, v) -> violations.merge(k, v, Integer::sum));
                compliant.addAll(r.compliant());
            }
            return new Result(violations, compliant);
        }

        static Result scanSource(String fqcn, String src) {
            String masked = JavaSourceScanningUtils.maskCommentsAndLiterals(src);
            String commentsMasked = JavaSourceScanningUtils.maskCommentsOnly(src);
            Map<String, Integer> violations = new TreeMap<>();
            List<String> compliant = new ArrayList<>();
            Matcher m = DECL.matcher(masked);
            while (m.find()) {
                int i = m.end();
                int depth = 1;
                while (i < masked.length() && depth > 0) {
                    char c = masked.charAt(i);
                    if (c == '<') {
                        depth++;
                    } else if (c == '>') {
                        depth--;
                    }
                    i++;
                }
                Matcher nm = NAME.matcher(masked).region(i, masked.length());
                if (!nm.lookingAt()) {
                    continue;
                }
                String name = nm.group(1);
                int start = Math.max(masked.lastIndexOf(';', m.start()),
                        Math.max(masked.lastIndexOf('{', m.start()), masked.lastIndexOf('}', m.start()))) + 1;
                Boolean ok = judge(commentsMasked.substring(start, m.start()), masked.substring(start, m.start()), name);
                if (ok == null) {
                    continue;
                }
                String key = fqcn + "#" + name;
                if (ok) {
                    compliant.add(key);
                } else {
                    violations.merge(key, 1, Integer::sum);
                }
            }
            return new Result(violations, compliant);
        }

        /** null = 静的な並び順が無く判定対象外、true = 末尾に id あり、false = 違反。 */
        private static Boolean judge(String annotations, String annotationsMasked, String methodName) {
            Matcher q = QUERY.matcher(annotationsMasked);
            if (q.find()) {
                // countQuery 属性（件数用で ORDER BY を持たない）を外し、取得クエリ（value）だけを読む。
                String text = annotations.substring(q.end());
                String textMasked = annotationsMasked.substring(q.end());
                Matcher cq = COUNT_QUERY.matcher(textMasked);
                if (cq.find()) {
                    Matcher next = NEXT_ATTRIBUTE.matcher(textMasked);
                    int end = next.find(cq.end()) ? next.start() : text.length();
                    text = text.substring(0, cq.start()) + text.substring(end);
                }
                StringBuilder sql = new StringBuilder();
                Matcher tb = TEXT_BLOCK.matcher(text);
                while (tb.find()) {
                    sql.append(tb.group(1)).append(' ');
                }
                Matcher sl = STRING.matcher(TEXT_BLOCK.matcher(text).replaceAll(" "));
                while (sl.find()) {
                    sql.append(sl.group(1)).append(' ');
                }
                Matcher ob = ORDER_BY.matcher(sql);
                int last = -1;
                while (ob.find()) {
                    last = ob.end();
                }
                if (last < 0) {
                    return null;
                }
                String tail = TRAILING_CLAUSE.split(sql.substring(last), 2)[0];
                String lastTerm = tail.substring(tail.lastIndexOf(',') + 1).strip();
                while (lastTerm.endsWith(")")) {
                    lastTerm = lastTerm.substring(0, lastTerm.length() - 1).strip();
                }
                lastTerm = NULLS.matcher(lastTerm).replaceAll("");
                return LAST_TERM_ID.matcher(lastTerm).matches();
            }
            int ob = methodName.lastIndexOf("OrderBy");
            if (ob < 0) {
                return null;
            }
            return DERIVED_LAST_ID.matcher(methodName.substring(ob + "OrderBy".length())).find();
        }

        private static List<Path> repositoryFiles(Path root) {
            try (Stream<Path> walk = Files.walk(root)) {
                return walk.filter(p -> p.getFileName().toString().endsWith("Repository.java"))
                        .sorted()
                        .collect(Collectors.toList());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static String toFqcn(Path root, Path file) {
            String s = root.relativize(file).toString().replace('\\', '/').replace('/', '.');
            return s.substring(0, s.length() - ".java".length());
        }
    }

    private static Map<String, Integer> readFreezeList() throws IOException {
        Path file = FREEZE_FILE;
        if (!Files.isRegularFile(file)) {
            file = Paths.get("backend").resolve(FREEZE_FILE);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("凍結リストが見つからない: " + FREEZE_FILE);
        }
        Map<String, Integer> frozen = new TreeMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            int x = t.lastIndexOf('×');
            if (x < 0) {
                throw new IllegalStateException("凍結行の形式は FQCN#メソッド×出現数: " + t);
            }
            if (frozen.put(t.substring(0, x).strip(), Integer.parseInt(t.substring(x + 1).strip())) != null) {
                throw new IllegalStateException("凍結行が重複している: " + t);
            }
        }
        return frozen;
    }

    private static Path sourceRoot() {
        for (String candidate : new String[]{"src/main/java", "backend/src/main/java"}) {
            Path p = Paths.get(candidate);
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        throw new IllegalStateException("src/main/java が見つからない（cwd=" + Paths.get("").toAbsolutePath() + "）");
    }
}
