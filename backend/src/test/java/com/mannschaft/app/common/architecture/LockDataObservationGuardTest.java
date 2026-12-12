package com.mannschaft.app.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 番人: {@code performance_schema.data_locks.LOCK_DATA} で待機を絞る観測は、<b>同じメソッドの中で</b>観測の直前に
 * {@code LockDataPageResidency.touch} で対象行のページを載せ直していること（CMP-261212-0237）。
 *
 * <h2>塞ぐ欠陥（実在した形）</h2>
 * <p>InnoDB は LOCK_DATA（ロックされた行の主キー値）を、その行のページがバッファプールに載っているときにしか作らず、
 * 載っていなければ NULL を返す。ロック待ちの間は待つ側も保持側もページに触れないので、追い出されると待機は続いているのに
 * {@code LOCK_DATA = ?} に一致しない。2026-12-11〜12 の CI で ShiftBudgetFailedEventRetryContractIT・
 * ShiftBudgetConsumptionCancelRaceIT がこれで「待機が成立しない」と落ちた（待つ側は保持側の解放まで待ち続けていた）。</p>
 *
 * <h2>判定規則</h2>
 * <p>{@code src/test/java} 配下の Java ソースで、コメントを除いた本文（文字列リテラル・テキストブロックを含む）にある
 * {@code LOCK_DATA =} / {@code LOCK_DATA IN}（大文字小文字を問わない）の 1 つ 1 つについて、それを含むメソッド
 * （型の直下のメンバーの本体。中のラムダ・匿名クラスも含む）の中に、コメントでない {@code LockDataPageResidency.touch(}
 * が無ければ違反とする。照合をファイル単位にしないのは、同じファイルの別の観測に touch が残っていると、片方の touch を
 * 消しても検出できないため。メソッドの外（フィールドの定数など）にある条件も違反とする（観測するメソッドで touch すること）。</p>
 *
 * <h2>正しい直し方</h2>
 * <ol>
 *   <li>LOCK_DATA の条件で照会するメソッドの中で、照会の直前（ポーリングなら毎回）に
 *       {@code LockDataPageResidency.touch(接続, 表, 主キー)} を呼ぶ。</li>
 *   <li>または LOCK_DATA を使わず、保持側が掴んだロックの {@code ENGINE_LOCK_ID} で待機辺を照合する
 *       （先例: {@code InviteAcceptanceItSupport#captureTokenLock}）。</li>
 * </ol>
 */
@DisplayName("番人: LOCK_DATA で絞るロック待ち観測は同じメソッドでページを載せ直してから数える（CMP-261212-0237）")
class LockDataObservationGuardTest {

    /** LOCK_DATA を条件に使う SQL 断片。 */
    static final Pattern LOCK_DATA_PREDICATE = Pattern.compile("(?i)\\bLOCK_DATA\\s*(=|IN\\b)");

    private static final Pattern TOUCH_CALL = Pattern.compile("\\bLockDataPageResidency\\s*\\.\\s*touch\\s*\\(");

    /** 型宣言の見出し（class / interface / enum / record）。 */
    private static final Pattern TYPE_HEADER =
            Pattern.compile("\\b(class|interface|enum)\\s+[A-Za-z_$][\\w$]*|\\brecord\\s+[A-Za-z_$][\\w$]*\\s*[(<]");

    /** メソッド・コンストラクタの見出しの終わり（引数の閉じ括弧、続く throws 節）。 */
    private static final Pattern METHOD_HEADER_END =
            Pattern.compile("\\)\\s*(throws\\s+[\\w$.]+(\\s*,\\s*[\\w$.]+)*)?\\s*$");

    /** レコードの簡潔コンストラクタの見出し（{@code public Foo}）。 */
    private static final Pattern COMPACT_CONSTRUCTOR =
            Pattern.compile("(?s)(@[\\w$.]+(\\([^)]*\\))?\\s+)*((public|protected|private)\\s+)?[A-Z][\\w$]*");

    /**
     * 適法な例外（ファイル名 → 理由）。合否の判定に LOCK_DATA を使わないものだけを置く。
     */
    private static final Map<String, String> ALLOWED = Map.of(
            "InviteAcceptanceItSupport.java",
            "合否は保持側ロックの ENGINE_LOCK_ID で照合する。LOCK_DATA は時間切れ時の診断の分類（NULL も分類）にしか使わない",
            "LockDataPageResidency.java",
            "本規則の直し方を提供するクラス自身");

    @Test
    @DisplayName("LOCK_DATA で絞る観測のあるメソッドは LockDataPageResidency.touch を呼ぶ")
    void lockDataObservationsTouchPagesFirst() throws IOException {
        Path root = TransactionalTestNotificationObservationGuardTest.testSourceRoot();
        List<String> violations = new ArrayList<>();
        int observed = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String name = path.getFileName().toString();
                if (ALLOWED.containsKey(name) || path.toString().replace('\\', '/')
                        .contains("com/mannschaft/app/common/architecture/")) {
                    continue;
                }
                String source = Files.readString(path, StandardCharsets.UTF_8);
                observed += predicateLines(source).size();
                for (int line : violationLines(source)) {
                    violations.add(root.relativize(path) + ":" + line);
                }
            }
        }
        assertThat(observed).as("走査が LOCK_DATA の観測を 1 つも見つけないのは走査の故障").isPositive();
        assertThat(violations)
                .as("LOCK_DATA で絞る観測は、そのメソッドの中で照会の直前に LockDataPageResidency.touch を呼ぶこと"
                        + "（ページが追い出されると LOCK_DATA は NULL になり、続いている待機を数えられない）")
                .isEmpty();
    }

    @Test
    @DisplayName("検出規則は SQL の述語を拾い、列の取得や NULL の投影は拾わない")
    void predicatePatternDetectsFilterOnly() {
        assertThat(LOCK_DATA_PREDICATE.matcher("AND l.LOCK_DATA = ?").find()).isTrue();
        assertThat(LOCK_DATA_PREDICATE.matcher("AND l.LOCK_DATA='1'").find()).isTrue();
        assertThat(LOCK_DATA_PREDICATE.matcher("(l.OBJECT_NAME = 'x' AND l.LOCK_DATA IN (?, ?))").find()).isTrue();
        assertThat(LOCK_DATA_PREDICATE.matcher("and requested.lock_data = ?").find()).isTrue();
        assertThat(LOCK_DATA_PREDICATE.matcher("l.OBJECT_NAME, l.INDEX_NAME, l.LOCK_DATA, l.LOCK_MODE").find()).isFalse();
        assertThat(LOCK_DATA_PREDICATE.matcher("CAST(NULL AS CHAR) AS LOCK_DATA FROM").find()).isFalse();
        assertThat(LOCK_DATA_PREDICATE.matcher("rows.getString(\"LOCK_DATA\")").find()).isFalse();
    }

    @Test
    @DisplayName("照合は観測のメソッドごと: 同じファイルの片方の観測から touch を消すと、その観測だけが違反になる")
    void touchIsMatchedPerMethod() {
        String both = """
                class Sample {
                    long first(java.sql.Connection c) throws Exception {
                        LockDataPageResidency.touch(c, "users", 1L);
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }

                    void second(java.sql.Connection c) throws Exception {
                        await().until(() -> {
                            LockDataPageResidency.touch(c, "teams", 2L);
                            return count(c, \"""
                                    SELECT COUNT(*) FROM performance_schema.data_locks l
                                    WHERE l.LOCK_DATA IN (?, ?)
                                    \""") > 0;
                        });
                    }
                }
                """;
        assertThat(violationLines(both)).as("両方の観測が同じメソッドで touch している").isEmpty();

        String secondTouchRemoved = both.replace("LockDataPageResidency.touch(c, \"teams\", 2L);", "");
        assertThat(violationLines(secondTouchRemoved)).as("ファイル内に別の touch が残っていても、touch を消した観測は違反")
                .containsExactly(12);

        String firstTouchRemoved = both.replace("LockDataPageResidency.touch(c, \"users\", 1L);", "");
        assertThat(violationLines(firstTouchRemoved)).containsExactly(4);
    }

    @Test
    @DisplayName("touch が別のメソッド・コメントの中・メソッドの外にあるだけでは違反。コメント中の LOCK_DATA は拾わない")
    void touchElsewhereDoesNotCount() {
        String otherMethod = """
                class Sample {
                    long outer(java.sql.Connection c) throws Exception {
                        LockDataPageResidency.touch(c, "users", 1L);
                        return inner(c);
                    }

                    long inner(java.sql.Connection c) throws Exception {
                        String json = "{\\"a\\": {}}"; char brace = '{';
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(otherMethod)).as("touch が別メソッドにあるだけ（文字列・文字の波括弧も数えない）")
                .containsExactly(9);

        String commentedTouch = """
                class Sample {
                    long only(java.sql.Connection c) throws Exception {
                        // LockDataPageResidency.touch(c, "users", 1L);
                        /* LockDataPageResidency.touch(c, "users", 1L); */
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(commentedTouch)).containsExactly(5);

        String constant = """
                class Sample {
                    private static final String SQL = "SELECT 1 FROM performance_schema.data_locks WHERE LOCK_DATA = ?";

                    long only(java.sql.Connection c) throws Exception {
                        LockDataPageResidency.touch(c, "users", 1L);
                        return count(c, SQL);
                    }
                }
                """;
        assertThat(violationLines(constant)).as("メソッドの外の条件は違反").containsExactly(2);

        String commentOnly = """
                class Sample {
                    /** LOCK_DATA = ? で絞ると NULL を取りこぼす。 */
                    void doc() {
                        // AND l.LOCK_DATA = ?
                    }
                }
                """;
        assertThat(violationLines(commentOnly)).isEmpty();
    }

    @Test
    @DisplayName("文字列・テキストブロックの中の「touch(」は呼び出しとして数えない")
    void touchInsideLiteralDoesNotCount() {
        String inString = """
                class Sample {
                    long only(java.sql.Connection c) throws Exception {
                        String note = "LockDataPageResidency.touch(c, \\"users\\", 1L);";
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(inString)).containsExactly(4);

        String inTextBlock = """
                class Sample {
                    long only(java.sql.Connection c) throws Exception {
                        String note = \"""
                                LockDataPageResidency.touch(c, "users", 1L);
                                \""";
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(inTextBlock)).containsExactly(6);
    }

    @Test
    @DisplayName("ローカルクラスの別メソッドの touch は外側のメソッドの観測に流用しない（逆も同じ）")
    void localClassTouchIsNotShared() {
        String outerObservation = """
                class Sample {
                    long outer(java.sql.Connection c) throws Exception {
                        class Helper {
                            void warm() throws Exception {
                                LockDataPageResidency.touch(c, "users", 1L);
                            }
                        }
                        new Helper().warm();
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(outerObservation)).containsExactly(9);

        String innerObservation = """
                class Sample {
                    long outer(java.sql.Connection c) throws Exception {
                        LockDataPageResidency.touch(c, "users", 1L);
                        class Helper {
                            long count() throws Exception {
                                return query(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                            }
                        }
                        return new Helper().count();
                    }
                }
                """;
        assertThat(violationLines(innerObservation)).containsExactly(6);
    }

    @Test
    @DisplayName("フィールドの初期化式（ブロックラムダ・匿名クラス）はメソッド本体として扱わず、中の条件は違反")
    void fieldInitializerIsNotAMethod() {
        String lambdaField = """
                class Sample {
                    private final java.util.concurrent.Callable<Long> probe = () -> {
                        LockDataPageResidency.touch(connection, "users", 1L);
                        return count("SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    };
                }
                """;
        assertThat(violationLines(lambdaField)).containsExactly(4);

        String anonymousField = """
                class Sample {
                    private final java.util.concurrent.Callable<Long> probe = new java.util.concurrent.Callable<>() {
                        LockDataPageResidency.touch(connection, "users", 1L);
                        long n = count("SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    };
                }
                """;
        assertThat(violationLines(anonymousField)).containsExactly(4);

        String method = """
                class Sample {
                    @Deprecated(since = "1")
                    long probe(java.sql.Connection c) throws java.sql.SQLException, InterruptedException {
                        LockDataPageResidency.touch(c, "users", 1L);
                        return count(c, "SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }

                    static {
                        LockDataPageResidency.touch(connection, "users", 1L);
                        count("SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?");
                    }
                }
                """;
        assertThat(violationLines(method)).as("注釈の = や throws 節があってもメソッド・初期化子は本体").isEmpty();
    }

    @Test
    @DisplayName("テキストブロックの終端は、直前のバックスラッシュが奇数個のときだけエスケープ済みとみなす")
    void textBlockEndHonoursBackslashParity() {
        String evenBackslashes = String.join("\n",
                "class Sample {",
                "    long only(java.sql.Connection c) throws Exception {",
                "        String path = \"\"\"",
                "                C:\\\\\"\"\";",
                "        LockDataPageResidency.touch(c, \"users\", 1L);",
                "        return count(c, \"SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?\");",
                "    }",
                "}",
                "");
        assertThat(violationLines(evenBackslashes)).as("\\\\ の後の \"\"\" は終端。続く touch は呼び出し").isEmpty();

        String oddBackslash = String.join("\n",
                "class Sample {",
                "    long only(java.sql.Connection c) throws Exception {",
                "        String text = \"\"\"",
                "                a \\\"\"\" LockDataPageResidency.touch(c, \"users\", 1L);",
                "                \"\"\";",
                "        return count(c, \"SELECT COUNT(*) FROM performance_schema.data_locks WHERE LOCK_DATA = ?\");",
                "    }",
                "}",
                "");
        assertThat(violationLines(oddBackslash)).as("\\\"\"\" はエスケープで、touch はテキストブロックの中").containsExactly(6);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定
    // ═════════════════════════════════════════════════════════════════════

    /** LOCK_DATA の条件のうち、それを含むメソッドに touch が無いものの行番号（1 始まり）。 */
    static List<Integer> violationLines(String source) {
        Masked masked = mask(source);
        List<int[]> units = memberBodies(masked.codeOnly());
        List<Integer> touches = new ArrayList<>();
        // 呼び出しだけを数える（文字列・テキストブロック・コメントの中の「touch(」は数えない）。
        Matcher touch = TOUCH_CALL.matcher(masked.codeOnly());
        while (touch.find()) {
            touches.add(touch.start());
        }
        List<Integer> lines = new ArrayList<>();
        for (int offset : predicateOffsets(masked.noComments())) {
            int[] unit = innermost(units, offset);
            // touch も最内側のメンバーへ割り当て、同じメンバーのときだけ照合する（ローカルクラスの別メソッドの touch を
            // 外側のメソッドの観測に流用しない）。
            boolean touched = unit != null
                    && touches.stream().anyMatch(t -> innermost(units, t) == unit);
            if (!touched) {
                lines.add(lineOf(source, offset));
            }
        }
        return lines;
    }

    private static List<Integer> predicateLines(String source) {
        return predicateOffsets(mask(source).noComments()).stream().map(o -> lineOf(source, o)).toList();
    }

    private static List<Integer> predicateOffsets(String noComments) {
        List<Integer> offsets = new ArrayList<>();
        Matcher predicate = LOCK_DATA_PREDICATE.matcher(noComments);
        while (predicate.find()) {
            offsets.add(predicate.start());
        }
        return offsets;
    }

    private static int[] innermost(List<int[]> units, int offset) {
        int[] best = null;
        for (int[] unit : units) {
            if (unit[0] < offset && offset < unit[1] && (best == null || unit[0] > best[0])) {
                best = unit;
            }
        }
        return best;
    }

    private static int lineOf(String source, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) {
            if (source.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * 型の直下のメンバー（メソッド・初期化子）の本体の範囲（開き波括弧・閉じ波括弧の位置）を返す。
     * 文字列・コメントを潰した本文で波括弧を数え、見出しが型宣言の波括弧を「型の本体」とみなす。
     */
    private static List<int[]> memberBodies(String codeOnly) {
        enum Kind { TYPE, MEMBER, OTHER }
        record Open(Kind kind, int start) { }
        Deque<Open> stack = new ArrayDeque<>();
        List<int[]> units = new ArrayList<>();
        int headerStart = 0;
        for (int i = 0; i < codeOnly.length(); i++) {
            char c = codeOnly.charAt(i);
            if (c == '{') {
                String header = codeOnly.substring(headerStart, i);
                Kind kind;
                if (TYPE_HEADER.matcher(header).find()) {
                    kind = Kind.TYPE;
                } else if (!stack.isEmpty() && stack.peek().kind() == Kind.TYPE && isMethodOrInitializer(header)) {
                    kind = Kind.MEMBER;
                } else {
                    kind = Kind.OTHER;
                }
                stack.push(new Open(kind, i));
                headerStart = i + 1;
            } else if (c == '}') {
                if (!stack.isEmpty()) {
                    Open open = stack.pop();
                    if (open.kind() == Kind.MEMBER) {
                        units.add(new int[] {open.start(), i});
                    }
                }
                headerStart = i + 1;
            } else if (c == ';') {
                headerStart = i + 1;
            }
        }
        return units;
    }

    /**
     * 型の直下の波括弧の見出しが、メソッド・コンストラクタ・初期化子（{@code static} を含む）・レコードの簡潔コンストラクタの
     * ものか。フィールドの初期化式（括弧の外に {@code =} や {@code ->} がある、ブロックラムダ・匿名クラスの代入）は
     * メソッド本体として扱わない。
     */
    private static boolean isMethodOrInitializer(String header) {
        String trimmed = header.strip();
        int depth = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && (c == '=' || (c == '-' && i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '>'))) {
                return false;
            }
        }
        return trimmed.isEmpty() || trimmed.equals("static")
                || METHOD_HEADER_END.matcher(trimmed).find()
                || COMPACT_CONSTRUCTOR.matcher(trimmed).matches();
    }

    /** noComments: コメントを空白にした本文。codeOnly: さらに文字列・文字・テキストブロックの中身も空白にした本文。 */
    private record Masked(String noComments, String codeOnly) { }

    private static Masked mask(String source) {
        StringBuilder noComments = new StringBuilder(source);
        StringBuilder codeOnly = new StringBuilder(source);
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            char next = i + 1 < n ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                int end = source.indexOf('\n', i);
                end = end < 0 ? n : end;
                blank(noComments, i, end);
                blank(codeOnly, i, end);
                i = end;
            } else if (c == '/' && next == '*') {
                int end = source.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                blank(noComments, i, end);
                blank(codeOnly, i, end);
                i = end;
            } else if (source.startsWith("\"\"\"", i)) {
                int end = source.indexOf("\"\"\"", i + 3);
                // 直前に続くバックスラッシュが奇数個のときだけ、引用符はエスケープ済み（終端ではない）。
                while (end > 0 && precedingBackslashes(source, end) % 2 == 1) {
                    end = source.indexOf("\"\"\"", end + 1);
                }
                end = end < 0 ? n : end + 3;
                blank(codeOnly, i + 3, Math.max(i + 3, end - 3));
                i = end;
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && source.charAt(j) != c && source.charAt(j) != '\n') {
                    j += source.charAt(j) == '\\' ? 2 : 1;
                }
                int end = Math.min(n, j + 1);
                blank(codeOnly, i + 1, Math.max(i + 1, end - 1));
                i = end;
            } else {
                i++;
            }
        }
        return new Masked(noComments.toString(), codeOnly.toString());
    }

    private static int precedingBackslashes(String source, int index) {
        int count = 0;
        for (int k = index - 1; k >= 0 && source.charAt(k) == '\\'; k--) {
            count++;
        }
        return count;
    }

    private static void blank(StringBuilder text, int from, int to) {
        for (int k = from; k < to && k < text.length(); k++) {
            if (text.charAt(k) != '\n') {
                text.setCharAt(k, ' ');
            }
        }
    }
}
