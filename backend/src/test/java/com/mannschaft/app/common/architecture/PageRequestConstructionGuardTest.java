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
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人（CMP-261204-1815 AC-11）: HTTP 由来の page / size / limit を検証せずにページ要求を組み立てる
 * 「生の構築」を新たに書かせない。
 *
 * <h2>なぜこの番人が要るのか</h2>
 * <p>{@code PageRequest.of(page, size)} は {@code page<0}・{@code size<1} で
 * {@link IllegalArgumentException} を投げ、{@code GlobalExceptionHandler} の最終ハンドラで
 * <b>500 + error_reports HIGH</b> になる。巨大な page では {@code page*size} が int を桁あふれし、
 * SQL の OFFSET が負になってやはり 500 になる。手計算の {@code page * size} も同じ穴を持つ。
 * 正本は {@code com.mannschaft.app.common.paging.PageRequests}（400 COMMON_001・上限丸め・桁あふれ検査）。</p>
 *
 * <h2>検出対象</h2>
 * <ol>
 *   <li>{@code PageRequest.of(...)}（Sort 付きを含む。複数行・FQCN 修飾も括弧対応で拾う）</li>
 *   <li>{@code import static ...PageRequest.of} / {@code PageRequest.*} を持つファイルの裸の {@code of(...)}</li>
 *   <li>{@code Pageable.ofSize(...)} / {@code PageRequest.ofSize(...)}</li>
 *   <li>offset の手計算 {@code page * size}（逆順 {@code size * page}、{@code (long)} キャスト、
 *       {@code safeSize} / {@code perPage} / {@code limit} のような接頭辞・別名、getter 呼び出しも含む。
 *       {@code offset =} のような代入先の名前には依存しない）</li>
 * </ol>
 * <p>コメント・文字列・テキストブロックは {@link JavaSourceScanningUtils#maskCommentsAndLiterals} で伏せてから走査する。</p>
 *
 * <h2>本テストは ArchUnit ではない</h2>
 * <p>引数式の形（{@code page * size}）や static import 経由の裸呼び出しはバイトコードから判定しにくいため、
 * {@link PagingTotalCountSizeGuardTest} と同じソース走査型にした。ArchUnit の凍結ストア
 * （{@code src/test/resources/archunit_store}）は使わず、独自の凍結リスト
 * （{@code src/test/resources/paging_guard/page_request_construction_freeze.txt}）を使う。</p>
 *
 * <h2>凍結リストの位置づけ【必読】</h2>
 * <ul>
 *   <li>キーは {@code FQCN#メソッド×出現数}。出現数が凍結値を超えたら fail（同じメソッドに足すのも禁止）、
 *       下回ったら凍結値を下げることを求めて fail（是正と同じ PR で行を直す）。</li>
 *   <li>凍結の総出現数は {@link #FREEZE_TOTAL_CEILING} を超えてはならない（単調減少）。
 *       是正で減らしたら、同じ PR でこの定数も下げる。新規の生構築を凍結へ足して逃げることは禁止。</li>
 *   <li>ヘルパ本体 {@code PageRequests} は FQCN 単位で除外する。</li>
 *   <li>第1段で是正したメソッド（{@link #STAGE1_FIXED}）は凍結に載せてはならず、出現 0 を要求する。</li>
 * </ul>
 */
@DisplayName("番人: ページ要求の生の構築（PageRequest.of / ofSize / offset 手計算）を新たに書かない")
class PageRequestConstructionGuardTest {

    /** 凍結リストの総出現数の上限（初期値＝第1段完了時点の実測）。減らしたら同じ PR で下げる。 */
    static final int FREEZE_TOTAL_CEILING = 414;

    /** 凍結リストのキー数（FQCN#メソッド）の上限（初期値＝第1段完了時点の実測）。 */
    static final int FREEZE_KEY_CEILING = 380;

    private static final String HELPER_FQCN = "com.mannschaft.app.common.paging.PageRequests";

    /** 第1段（CMP-261204-1815）で PageRequests 経由へ是正したメソッド。凍結に載せず、出現 0 を要求する。 */
    static final List<String> STAGE1_FIXED = List.of(
            "com.mannschaft.app.event.controller.TeamEventController#listEvents",
            "com.mannschaft.app.event.controller.OrgEventController#listEvents",
            "com.mannschaft.app.event.controller.EventRegistrationController#listRegistrations",
            "com.mannschaft.app.event.controller.EventTicketController#listTickets",
            "com.mannschaft.app.event.controller.EventCheckinController#listCheckins",
            "com.mannschaft.app.todo.service.TodoService#listTodos",
            "com.mannschaft.app.todo.service.TodoCommentService#listComments",
            "com.mannschaft.app.todo.service.TodoSharedMemoService#getSharedMemos",
            "com.mannschaft.app.chart.controller.ChartRecordController#listCharts",
            "com.mannschaft.app.chart.controller.ChartRecordController#listCustomerCharts",
            "com.mannschaft.app.chart.controller.ChartMyController#listMyCharts",
            "com.mannschaft.app.auth.service.AuditLogQueryService#getAdminLogs",
            "com.mannschaft.app.auth.service.AuditLogQueryService#getMyLogs",
            "com.mannschaft.app.auth.service.AuditLogQueryService#getTeamAuditLogs",
            "com.mannschaft.app.auth.service.AuditLogQueryService#getOrganizationAuditLogs",
            "com.mannschaft.app.auth.service.AuditLogQueryService#findBySourceAndSourceId");

    private static final Path FREEZE_FILE =
            Paths.get("src", "test", "resources", "paging_guard", "page_request_construction_freeze.txt");

    // ────────────────────────────────────────────────────────────
    // 本番コードに対する検査
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("新規の生構築は無い（既存は凍結リストの出現数まで。超過・未登録は fail、減少は凍結値の更新を要求）")
    void noNewRawPageRequestConstruction() throws IOException {
        Path root = sourceRoot();
        Map<String, Integer> found = Scanner.scanTree(root);
        Map<String, Integer> frozen = readFreezeList();

        // 走査経路の自己検証: 違反ゼロと「探せていない」を区別するため、ヘルパの呼び出し数を数える。
        assertThat(Scanner.countHelperCalls(root))
                .as("production から PageRequests.* の呼び出しを 1 件も検出できない（走査パスが壊れた可能性）")
                .isPositive();

        List<String> grown = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Integer> e : found.entrySet()) {
            int allowed = frozen.getOrDefault(e.getKey(), 0);
            if (e.getValue() > allowed) {
                grown.add(e.getKey() + "×" + e.getValue() + "（凍結 " + allowed + "）");
            }
        }
        for (Map.Entry<String, Integer> e : frozen.entrySet()) {
            int now = found.getOrDefault(e.getKey(), 0);
            if (now < e.getValue()) {
                stale.add(e.getKey() + "×" + e.getValue() + " → 現在 " + now);
            }
        }

        assertThat(grown)
                .as("ページ要求の生の構築を新たに検出した。com.mannschaft.app.common.paging.PageRequests 経由へ直すこと"
                        + "（不正値は 400 COMMON_001、size は上限へ丸め、桁あふれは 400）。凍結リスト %s への追記は禁止。%n%s",
                        FREEZE_FILE, String.join(System.lineSeparator(), grown))
                .isEmpty();
        assertThat(stale)
                .as("是正で出現数が減った凍結行がある。%s の該当行の出現数を下げ（0 なら行を削除し）、"
                        + "FREEZE_TOTAL_CEILING / FREEZE_KEY_CEILING も同じ PR で下げること。%n%s",
                        FREEZE_FILE, String.join(System.lineSeparator(), stale))
                .isEmpty();
    }

    @Test
    @DisplayName("凍結リストは単調減少（総出現数・キー数が初期値を超えない）")
    void freezeListOnlyShrinks() throws IOException {
        Map<String, Integer> frozen = readFreezeList();
        int total = frozen.values().stream().mapToInt(Integer::intValue).sum();
        assertThat(total).as("凍結の総出現数が上限を超えた（新規の生構築を凍結へ足してはならない）")
                .isLessThanOrEqualTo(FREEZE_TOTAL_CEILING);
        assertThat(frozen.size()).as("凍結のキー数が上限を超えた").isLessThanOrEqualTo(FREEZE_KEY_CEILING);
    }

    @Test
    @DisplayName("ヘルパ本体と第1段の是正済みメソッドは凍結に載っておらず、生構築も 0")
    void stage1TargetsAreClean() throws IOException {
        Map<String, Integer> found = Scanner.scanTree(sourceRoot());
        Map<String, Integer> frozen = readFreezeList();
        for (String key : STAGE1_FIXED) {
            assertThat(frozen).as("第1段の是正済みメソッドを凍結してはならない: " + key).doesNotContainKey(key);
            assertThat(found.getOrDefault(key, 0)).as("第1段の是正済みメソッドに生構築が残っている: " + key).isZero();
        }
        assertThat(frozen.keySet()).noneMatch(k -> k.startsWith(HELPER_FQCN + "#"));
        assertThat(found.keySet()).noneMatch(k -> k.startsWith(HELPER_FQCN + "#"));
    }

    // ────────────────────────────────────────────────────────────
    // 種付き検体（検出器そのものの red を示す）
    // ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("種付き検体: 検出器が各パターンを拾う／伏せた箇所は拾わない")
    class Seeds {

        private static final String FQCN = "com.example.Seed";

        private Map<String, Integer> scan(String body) {
            return Scanner.scanSource(FQCN, "package com.example;\n" + body);
        }

        @Test
        @DisplayName("PageRequest.of（1 行）")
        void plainOf() {
            assertThat(scan("""
                    class Seed {
                        public Object list(int page, int size) {
                            return PageRequest.of(page, size);
                        }
                    }
                    """)).containsEntry(FQCN + "#list", 1);
        }

        @Test
        @DisplayName("PageRequest.of（Sort 付き・複数行・FQCN 修飾・入れ子括弧）")
        void sortedMultiLineOf() {
            assertThat(scan("""
                    class Seed {
                        public Object list(int page, int size) {
                            Object a = org.springframework.data.domain.PageRequest
                                    .of(
                                        page,
                                        Math.min(size, 100),
                                        Sort.by(Sort.Order.desc("createdAt")));
                            return a;
                        }
                    }
                    """)).containsEntry(FQCN + "#list", 1);
        }

        @Test
        @DisplayName("static import した裸の of(...)")
        void staticImportOf() {
            assertThat(Scanner.scanSource(FQCN, """
                    package com.example;
                    import static org.springframework.data.domain.PageRequest.of;
                    class Seed {
                        public Object list(int page, int size) {
                            return of(page, size);
                        }
                    }
                    """)).containsEntry(FQCN + "#list", 1);
        }

        @Test
        @DisplayName("static import が無ければ裸の of(...) は拾わない（List.of 等の誤検知防止）")
        void bareOfWithoutStaticImportIsIgnored() {
            assertThat(scan("""
                    class Seed {
                        public Object list() {
                            return java.util.List.of(1, 2);
                        }
                        public Object other() {
                            return of(1, 2);
                        }
                    }
                    """)).isEmpty();
        }

        @Test
        @DisplayName("Pageable.ofSize / PageRequest.ofSize")
        void ofSize() {
            assertThat(scan("""
                    class Seed {
                        public Object list(int size) {
                            Object a = Pageable.ofSize(size);
                            Object b = PageRequest.ofSize(size);
                            return a;
                        }
                    }
                    """)).containsEntry(FQCN + "#list", 2);
        }

        @Test
        @DisplayName("offset 手計算: page * size / 逆順 / (long) キャスト / 接頭辞付き・別名 / getter")
        void offsetByHand() {
            assertThat(scan("""
                    class Seed {
                        public long a(int page, int size) { return page * size; }
                        public long b(int page, int safeSize) { int offset = safeSize * page; return offset; }
                        public long c(int page, int size) { return (long) page * size; }
                        public long d(int page, int perPage) { return page * perPage; }
                        public long e(int page, int limit) { return limit * page; }
                        public long f(Req r) { return r.getPage() * r.getSize(); }
                    }
                    """))
                    .containsEntry(FQCN + "#a", 1)
                    .containsEntry(FQCN + "#b", 1)
                    .containsEntry(FQCN + "#c", 1)
                    .containsEntry(FQCN + "#d", 1)
                    .containsEntry(FQCN + "#e", 1)
                    .containsEntry(FQCN + "#f", 1);
        }

        @Test
        @DisplayName("page と無関係な掛け算・pageSize 同士は拾わない")
        void unrelatedMultiplicationIsIgnored() {
            assertThat(scan("""
                    class Seed {
                        public long a(int price, int quantity) { return price * quantity; }
                        public long b(int pageSize, int factor) { return pageSize * factor; }
                        public long c(int totalPages, int ratio) { return totalPages * ratio; }
                    }
                    """)).isEmpty();
        }

        @Test
        @DisplayName("コメント・文字列・テキストブロック中の記述は拾わない")
        void maskedRegionsAreIgnored() {
            assertThat(scan("""
                    class Seed {
                        // PageRequest.of(page, size)
                        /* Pageable.ofSize(size); page * size */
                        public String a() { return "PageRequest.of(page, size) page * size"; }
                    }
                    """)).isEmpty();
        }

        @Test
        @DisplayName("同一メソッドの複数出現は出現数として数える")
        void countsOccurrences() {
            assertThat(scan("""
                    class Seed {
                        public Object list(int page, int size) {
                            Object a = PageRequest.of(page, size);
                            Object b = PageRequest.of(page, size);
                            return PageRequest.of(page, size);
                        }
                    }
                    """)).containsEntry(FQCN + "#list", 3);
        }

        @Test
        @DisplayName("ヘルパ本体（PageRequests）は FQCN 単位で除外する")
        void helperIsExcluded() {
            assertThat(Scanner.scanSource(HELPER_FQCN, """
                    package com.mannschaft.app.common.paging;
                    final class PageRequests {
                        public static Object of(int page, int size) { return PageRequest.of(page, size); }
                        public static long offset(int page, int size) { return (long) page * size; }
                    }
                    """)).isEmpty();
        }
    }

    // ────────────────────────────────────────────────────────────
    // 走査器
    // ────────────────────────────────────────────────────────────

    static final class Scanner {

        private static final Pattern PAGE_REQUEST_OF = Pattern.compile("\\bPageRequest\\s*\\.\\s*of\\s*\\(");
        private static final Pattern OF_SIZE = Pattern.compile("\\b(?:Pageable|PageRequest)\\s*\\.\\s*ofSize\\s*\\(");
        private static final Pattern STATIC_IMPORT_OF = Pattern.compile(
                "(?m)^\\s*import\\s+static\\s+org\\.springframework\\.data\\.domain\\.PageRequest\\.(?:of|\\*)\\s*;");
        private static final Pattern BARE_OF = Pattern.compile("(?<![\\w$.])of\\s*\\(");
        private static final String OPERAND =
                "(?:\\(\\s*long\\s*\\)\\s*)?[A-Za-z_$][\\w$]*(?:\\s*\\.\\s*[A-Za-z_$][\\w$]*(?:\\(\\s*\\))?)*(?:\\(\\s*\\))?";
        private static final Pattern MULTIPLY = Pattern.compile(
                "(?<![\\w$.])(" + OPERAND + ")\\s*\\*\\s*(" + OPERAND + ")");
        private static final Pattern HELPER_CALL = Pattern.compile("\\bPageRequests\\s*\\.\\s*\\w+\\s*\\(");
        private static final Pattern METHOD_DECL = Pattern.compile(
                "(?m)^[ \\t]*(?:@[\\w.]+(?:\\([^)]*\\))?[ \\t]*\\r?\\n[ \\t]*)*"
                        + "(?:public|private|protected)\\s+(?:static\\s+)?(?:final\\s+)?(?:synchronized\\s+)?"
                        + "(?:<[^>]+>\\s+)?"
                        + "(?:[\\w.<>\\[\\],? ]+?)\\s+(\\w+)\\s*\\([^;{]*\\)\\s*"
                        + "(?:throws\\s+[\\w.,\\s]+)?\\{");

        private Scanner() {
        }

        static Map<String, Integer> scanTree(Path root) {
            Map<String, Integer> result = new TreeMap<>();
            for (Path file : javaFiles(root)) {
                String fqcn = toFqcn(root, file);
                scanSource(fqcn, read(file)).forEach((k, v) -> result.merge(k, v, Integer::sum));
            }
            return result;
        }

        static long countHelperCalls(Path root) {
            long count = 0;
            for (Path file : javaFiles(root)) {
                Matcher m = HELPER_CALL.matcher(JavaSourceScanningUtils.maskCommentsAndLiterals(read(file)));
                while (m.find()) {
                    count++;
                }
            }
            return count;
        }

        static Map<String, Integer> scanSource(String fqcn, String raw) {
            Map<String, Integer> result = new TreeMap<>();
            if (HELPER_FQCN.equals(fqcn)) {
                return result;
            }
            String code = JavaSourceScanningUtils.maskCommentsAndLiterals(raw);
            List<Integer> hits = new ArrayList<>();
            collectCalls(code, PAGE_REQUEST_OF, hits);
            collectCalls(code, OF_SIZE, hits);
            if (STATIC_IMPORT_OF.matcher(code).find()) {
                Matcher bare = BARE_OF.matcher(code);
                while (bare.find()) {
                    if (!isDeclaration(code, bare.start())) {
                        hits.add(bare.start());
                    }
                }
            }
            Matcher mul = MULTIPLY.matcher(code);
            while (mul.find()) {
                if (isOffsetPair(mul.group(1), mul.group(2))) {
                    hits.add(mul.start());
                }
            }

            if (hits.isEmpty()) {
                return result;
            }
            List<int[]> spans = new ArrayList<>();
            List<String> names = new ArrayList<>();
            Matcher md = METHOD_DECL.matcher(code);
            while (md.find()) {
                String name = md.group(1);
                if (isKeyword(name)) {
                    continue;
                }
                int open = md.end() - 1;
                int close = matching(code, open, '{', '}');
                if (close > 0) {
                    spans.add(new int[]{open, close});
                    names.add(name);
                }
            }

            for (int pos : hits) {
                String method = "(不明メソッド)";
                int best = Integer.MAX_VALUE;
                for (int i = 0; i < spans.size(); i++) {
                    int[] s = spans.get(i);
                    if (s[0] <= pos && pos < s[1] && (s[1] - s[0]) < best) {
                        best = s[1] - s[0];
                        method = names.get(i);
                    }
                }
                result.merge(fqcn + "#" + method, 1, Integer::sum);
            }
            return result;
        }

        /** 括弧対応で引数の閉じまで確認できた呼び出しだけを数える（宣言 {@code of(...) {} } 等を避ける）。 */
        private static void collectCalls(String code, Pattern p, List<Integer> hits) {
            Matcher m = p.matcher(code);
            while (m.find()) {
                int open = m.end() - 1;
                if (matching(code, open, '(', ')') > 0) {
                    hits.add(m.start());
                }
            }
        }

        /** {@code of(...)} の直後が {@code {} } ならメソッド宣言とみなす。 */
        private static boolean isDeclaration(String code, int start) {
            int open = code.indexOf('(', start);
            int close = matching(code, open, '(', ')');
            if (close < 0) {
                return true;
            }
            int i = close + 1;
            while (i < code.length() && Character.isWhitespace(code.charAt(i))) {
                i++;
            }
            return i < code.length() && (code.charAt(i) == '{' || code.startsWith("throws", i));
        }

        private static boolean isOffsetPair(String left, String right) {
            String a = lastName(left);
            String b = lastName(right);
            return (isPageLike(a) && isSizeLike(b)) || (isSizeLike(a) && isPageLike(b));
        }

        private static String lastName(String operand) {
            String s = operand.replaceAll("\\(\\s*long\\s*\\)", "").replaceAll("\\(\\s*\\)", "").strip();
            int dot = s.lastIndexOf('.');
            String name = (dot >= 0 ? s.substring(dot + 1) : s).strip().toLowerCase(Locale.ROOT);
            if (name.startsWith("get") && name.length() > 3) {
                name = name.substring(3);
            }
            return name;
        }

        private static boolean isPageLike(String name) {
            if (name.equals("perpage") || name.endsWith("size") || name.endsWith("pages")) {
                return false;
            }
            return name.endsWith("page") || name.endsWith("pagenumber") || name.endsWith("pageno")
                    || name.endsWith("pageindex");
        }

        private static boolean isSizeLike(String name) {
            return name.endsWith("size") || name.endsWith("limit") || name.equals("perpage");
        }

        private static boolean isKeyword(String name) {
            return switch (name) {
                case "if", "for", "while", "switch", "catch", "synchronized", "return", "new", "else", "try" -> true;
                default -> false;
            };
        }

        private static int matching(String s, int open, char o, char c) {
            if (open < 0 || open >= s.length() || s.charAt(open) != o) {
                return -1;
            }
            int depth = 0;
            for (int i = open; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == o) {
                    depth++;
                } else if (ch == c) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
            return -1;
        }
    }

    // ────────────────────────────────────────────────────────────
    // 入出力
    // ────────────────────────────────────────────────────────────

    private static Map<String, Integer> readFreezeList() throws IOException {
        Path file = FREEZE_FILE;
        if (!Files.isRegularFile(file)) {
            file = Paths.get("backend").resolve(FREEZE_FILE);
        }
        Map<String, Integer> frozen = new TreeMap<>();
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("凍結リストが見つからない: " + FREEZE_FILE);
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            int x = t.lastIndexOf('×');
            if (x < 0) {
                throw new IllegalStateException("凍結行の形式は FQCN#メソッド×出現数: " + t);
            }
            String key = t.substring(0, x).strip();
            int count = Integer.parseInt(t.substring(x + 1).strip());
            if (frozen.put(key, count) != null) {
                throw new IllegalStateException("凍結行が重複している: " + key);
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

    private static String toFqcn(Path root, Path file) {
        String s = root.relativize(file).toString().replace('\\', '/').replace('/', '.');
        return s.substring(0, s.length() - ".java".length());
    }

    private static List<Path> javaFiles(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
