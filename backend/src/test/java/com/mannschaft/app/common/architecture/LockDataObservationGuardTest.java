package com.mannschaft.app.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 番人: {@code performance_schema.data_locks.LOCK_DATA} で待機を絞る観測は、観測の直前に
 * {@code LockDataPageResidency.touch} で対象行のページを載せ直していること（CMP-261212-0237）。
 *
 * <h2>塞ぐ欠陥（実在した形）</h2>
 * <p>InnoDB は LOCK_DATA（ロックされた行の主キー値）を、その行のページがバッファプールに載っているときにしか作らず、
 * 載っていなければ NULL を返す。ロック待ちの間は待つ側も保持側もページに触れないので、追い出されると待機は続いているのに
 * {@code LOCK_DATA = ?} に一致しない。2026-12-11〜12 の CI で ShiftBudgetFailedEventRetryContractIT・
 * ShiftBudgetConsumptionCancelRaceIT がこれで「待機が成立しない」と落ちた（待つ側は保持側の解放まで待ち続けていた）。</p>
 *
 * <h2>判定規則</h2>
 * <p>{@code src/test/java} 配下の Java ソースで、コメント行を除いた行に {@code LOCK_DATA =} または {@code LOCK_DATA IN}
 * （大文字小文字を問わない）があるのに、同じファイルに {@code LockDataPageResidency.touch(} の呼び出しが無いものを違反とする。</p>
 *
 * <h2>正しい直し方</h2>
 * <ol>
 *   <li>観測の SQL を実行する直前（ポーリングなら毎回）に {@code LockDataPageResidency.touch(接続, 表, 主キー)} を呼ぶ。</li>
 *   <li>または LOCK_DATA を使わず、保持側が掴んだロックの {@code ENGINE_LOCK_ID} で待機辺を照合する
 *       （先例: {@code InviteAcceptanceItSupport#captureTokenLock}）。</li>
 * </ol>
 */
@DisplayName("番人: LOCK_DATA で絞るロック待ち観測はページを載せ直してから数える（CMP-261212-0237）")
class LockDataObservationGuardTest {

    private static final Path TEST_ROOT = TransactionalTestNotificationObservationGuardTest.testSourceRoot();

    /** LOCK_DATA を条件に使う SQL 断片。 */
    static final Pattern LOCK_DATA_PREDICATE = Pattern.compile("(?i)\\bLOCK_DATA\\s*(=|IN\\b)");

    private static final String TOUCH_CALL = "LockDataPageResidency.touch(";

    /**
     * 適法な例外（ファイル名 → 理由）。合否の判定に LOCK_DATA を使わないものだけを置く。
     */
    private static final Map<String, String> ALLOWED = Map.of(
            "InviteAcceptanceItSupport.java",
            "合否は保持側ロックの ENGINE_LOCK_ID で照合する。LOCK_DATA は時間切れ時の診断の分類（NULL も分類）にしか使わない",
            "LockDataPageResidency.java",
            "本規則の直し方を提供するクラス自身");

    @Test
    @DisplayName("LOCK_DATA で絞る観測のあるテストソースは LockDataPageResidency.touch を呼ぶ")
    void lockDataObservationsTouchPagesFirst() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(TEST_ROOT)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String name = path.getFileName().toString();
                if (ALLOWED.containsKey(name) || path.toString().replace('\\', '/')
                        .contains("com/mannschaft/app/common/architecture/")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
                List<Integer> hits = new ArrayList<>();
                for (int i = 0; i < lines.size(); i++) {
                    if (!isComment(lines.get(i)) && LOCK_DATA_PREDICATE.matcher(lines.get(i)).find()) {
                        hits.add(i + 1);
                    }
                }
                if (!hits.isEmpty() && lines.stream().noneMatch(line -> line.contains(TOUCH_CALL))) {
                    violations.add(TEST_ROOT.relativize(path) + " 行 " + hits);
                }
            }
        }
        assertThat(violations)
                .as("LOCK_DATA で絞る観測は、観測の直前に LockDataPageResidency.touch で対象行のページを載せ直すこと"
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

    private static boolean isComment(String line) {
        String trimmed = line.strip();
        return trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*");
    }
}
