package com.mannschaft.app.common.authzpatrol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * 例外台帳（既知の違反）。テスト資源のテキスト 1 本、1 行 1 件、タブ区切り
 * {@code メソッド パス 主体 不変条件 理由}（受け入れ条件 AC-11）。実測の違反集合と完全一致で緑にする。
 */
public final class PatrolLedger {

    /** 行数の変化（AC-13）の違反は行ではなくテーブルを指す。メソッド列にこの値、パス列に {@code shard<N>/<テーブル名>} を置く。 */
    public static final String ROWCOUNT = "ROWCOUNT";
    public static final String LEDGER = "src/test/resources/authz_patrol/known_violations.tsv";

    private PatrolLedger() {
    }

    public record Diff(List<String> unexpected, List<String> fixed, List<String> gone) {
        public boolean clean() {
            return unexpected.isEmpty() && fixed.isEmpty() && gone.isEmpty();
        }
    }

    /** 台帳を読む（キー {@code メソッド\tパス\t主体\t不変条件} → 理由）。形の崩れ・重複・理由欠落は例外にする。 */
    public static Map<String, String> load() throws IOException {
        Path path = Files.exists(Paths.get(LEDGER)) ? Paths.get(LEDGER) : Paths.get("backend").resolve(LEDGER);
        return parse(Files.readAllLines(path, StandardCharsets.UTF_8));
    }

    static Map<String, String> parse(List<String> lines) {
        Map<String, String> ledger = new LinkedHashMap<>();
        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if (c.length != 5) {
                throw new IllegalStateException("例外台帳の列数が 5（メソッド/パス/主体/不変条件/理由）でない: " + line);
            }
            if (c[4].isBlank()) {
                throw new IllegalStateException("例外台帳の理由が空: " + line);
            }
            String key = c[0] + "\t" + c[1] + "\t" + c[2] + "\t" + c[3];
            if (ledger.put(key, c[4]) != null) {
                throw new IllegalStateException("例外台帳の重複行: " + line);
            }
        }
        return ledger;
    }

    /**
     * 実測の違反キー集合と台帳を突き合わせる。{@code scope} はこの比較の対象にする台帳行・実測行（shard・不変条件の絞り込み）。
     *
     * @param classificationKeys 分類台帳の {@code メソッド\tパス}（ここに無い行を指す台帳行は gone）
     */
    public static Diff compare(Set<String> actualKeys, Map<String, String> ledger, Set<String> classificationKeys,
                               Predicate<String> scope) {
        List<String> unexpected = new ArrayList<>();
        List<String> fixed = new ArrayList<>();
        List<String> gone = new ArrayList<>();
        for (String key : actualKeys) {
            if (scope.test(key) && !ledger.containsKey(key)) {
                unexpected.add(key);
            }
        }
        for (Map.Entry<String, String> e : ledger.entrySet()) {
            String key = e.getKey();
            if (!scope.test(key)) {
                continue;
            }
            String rowKey = key.substring(0, key.lastIndexOf('\t', key.lastIndexOf('\t') - 1));
            if (!key.startsWith(ROWCOUNT + "\t") && !classificationKeys.contains(rowKey)) {
                gone.add(key + "\t" + e.getValue());
            } else if (!actualKeys.contains(key)) {
                fixed.add(key + "\t" + e.getValue());
            }
        }
        return new Diff(unexpected, fixed, gone);
    }

    /** 台帳の行の所属する行キー（{@code メソッド\tパス}）の shard。 */
    public static int shardOfKey(String key) {
        String[] c = key.split("\t", 3);
        if (ROWCOUNT.equals(c[0])) {
            return Integer.parseInt(c[1].substring("shard".length(), c[1].indexOf('/')));
        }
        return PatrolShards.shardOf(c[0], c[1]);
    }

    /** 再生成モード用: 違反を台帳の行の形（理由つき）に整形する。 */
    public static List<String> format(Map<String, PatrolEngine.Violation> violations, Map<String, String> oldLedger) {
        Map<String, String> lines = new TreeMap<>();
        for (PatrolEngine.Violation v : violations.values()) {
            String reason = oldLedger.getOrDefault(v.key(), "初回実測: " + v.evidence() + "（要確認: 製品の欠陥か台帳の誤りか未断定）");
            lines.put(v.key(), v.key() + "\t" + reason.replace('\t', ' ').replace('\n', ' '));
        }
        return new ArrayList<>(lines.values());
    }
}
