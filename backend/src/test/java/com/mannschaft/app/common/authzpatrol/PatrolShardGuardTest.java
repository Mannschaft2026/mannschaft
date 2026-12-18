package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可巡回の入力（分類台帳）・分割（4 shard）・例外台帳の形の番人（受け入れ条件 AC-12、戦役 CMP-261216-0851）。Docker を要しない。
 *
 * <p>分割が重複・欠落なく分類台帳の全行と一致すること、分類台帳が元 TSV（範囲内画面が叩く API の scope=in）と一致すること、
 * 例外台帳が読める形で理由を持ち、実在する行を指すことを確かめる。巡回本体と同じ専用タスク（{@code authzPatrolTest}）で走る。</p>
 */
@Tag("authz-patrol")
@DisplayName("認可巡回の分割・入力・例外台帳の形の番人（AC-12）")
class PatrolShardGuardTest {

    private static final Set<String> CLASSES = Set.of("PUBLIC", "SELF", "SCOPE_MEMBER", "ADMIN", "DELEGATED", "UNDETERMINED");
    /** 違反型の既知一覧は {@link PatrolEngine#INVARIANTS}（正本）を引く。写しを持たない（登録漏れを起こさない。Codex 5回目の検分の指摘3）。 */
    private static final Set<String> INVARIANTS = PatrolEngine.INVARIANTS;
    /** 主体の既知一覧は {@link PatrolEngine.Subject} から引く（{@code -} は主体を持たない行数の比較 {@code WRITE_ROWS_CHANGED}）。 */
    private static final Set<String> SUBJECTS = java.util.stream.Stream.concat(
            java.util.Arrays.stream(PatrolEngine.Subject.values()).map(Enum::name), java.util.stream.Stream.of("-"))
            .collect(Collectors.toUnmodifiableSet());

    @Test
    @DisplayName("分類台帳のキー集合は、元 TSV の scope=in のキー集合と完全一致し、重複しない")
    void 分類台帳は元TSVと一致する() throws IOException {
        List<PatrolRow> rows = PatrolRow.loadClassification();
        Set<String> keys = rows.stream().map(PatrolRow::key).collect(Collectors.toCollection(TreeSet::new));
        assertThat(keys).as("分類台帳に重複行がない").hasSize(rows.size());
        assertThat(keys).as("分類台帳 %s と元 TSV %s の scope=in", PatrolRow.CLASSIFICATION, PatrolRow.SCREEN_APIS)
                .isEqualTo(new TreeSet<>(PatrolRow.loadScopeInKeys()));
        for (PatrolRow row : rows) {
            assertThat(CLASSES).as("区分 %s", row.key()).contains(row.classification());
        }
    }

    @Test
    @DisplayName("AC-12 4 shard の対象集合は、互いに重複せず、和集合が分類台帳の全行と一致し、どの shard も空でない")
    void 分割は重複も欠落もない() throws IOException {
        List<PatrolRow> all = PatrolRow.loadClassification();
        Set<String> union = new HashSet<>();
        int sum = 0;
        for (int shard = 0; shard < PatrolShards.TOTAL; shard++) {
            List<PatrolRow> part = PatrolShards.rowsOf(all, shard);
            assertThat(part).as("shard %d が空でない", shard).isNotEmpty();
            for (PatrolRow row : part) {
                assertThat(union.add(row.key())).as("行 %s が複数の shard にある", row.key()).isTrue();
            }
            sum += part.size();
        }
        assertThat(sum).as("shard の行数の合計").isEqualTo(all.size());
        assertThat(union).as("shard の和集合").isEqualTo(all.stream().map(PatrolRow::key).collect(Collectors.toSet()));
    }

    @Test
    @DisplayName("AC-12 各 shard の試験クラスが 0..3 すべてそろい、それぞれ自分の番号を返す（shard の試験クラスの欠落・番号の重複を検出する）")
    void shardの試験クラスがそろっている() throws Exception {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < PatrolShards.TOTAL; i++) {
            Class<?> c = Class.forName("com.mannschaft.app.common.authzpatrol.AuthzMatrixPatrolShard" + i + "IT");
            AuthzMatrixPatrolBase instance = (AuthzMatrixPatrolBase) c.getDeclaredConstructor().newInstance();
            assertThat(instance.shard()).isEqualTo(i);
            seen.add(instance.shard());
        }
        assertThat(seen).hasSize(PatrolShards.TOTAL);
    }

    @Test
    @DisplayName("例外台帳は読める形（5 列・理由あり・重複なし）で、既知の主体・不変条件を持ち、分類台帳に実在する行を指す")
    void 例外台帳の形() throws IOException {
        Map<String, String> ledger = PatrolLedger.load();
        Set<String> classificationKeys = PatrolRow.loadClassification().stream().map(PatrolRow::key).collect(Collectors.toSet());
        List<String> bad = new ArrayList<>();
        for (String key : ledger.keySet()) {
            String[] c = key.split("\t", -1);
            boolean rowCount = PatrolLedger.ROWCOUNT.equals(c[0]);
            if (!INVARIANTS.contains(c[3]) || !SUBJECTS.contains(c[2])) {
                bad.add("未知の主体・不変条件: " + key);
            } else if (!rowCount && !classificationKeys.contains(c[0] + "\t" + c[1])) {
                bad.add("分類台帳に無い行: " + key);
            } else if (rowCount && !c[3].equals("WRITE_ROWS_CHANGED")) {
                bad.add("ROWCOUNT の不変条件が WRITE_ROWS_CHANGED でない: " + key);
            }
        }
        assertThat(bad).isEmpty();
    }

    /** 巡回のソース（違反を生成し得るのはこのパッケージの試験側の本体）。 */
    private static final String PATROL_SOURCE_DIR = "backend/src/test/java/com/mannschaft/app/common/authzpatrol";

    @Test
    @DisplayName("巡回の本体が書く違反型らしい名前（_2XX・_5XX・_HIDING・_CHANGED・_TENANT・_DENIED・_PATH で終わる大文字の文字列）は、すべて PatrolEngine.INVARIANTS に登録されている")
    void 巡回が生成しうる違反型は既知一覧にある() throws IOException {
        java.util.regex.Pattern literal = java.util.regex.Pattern.compile(
                "\"([A-Z][A-Z0-9_]*(?:_2XX|_5XX|_HIDING|_CHANGED|_TENANT|_DENIED|_PATH))\"");
        Set<String> found = new TreeSet<>();
        java.nio.file.Path dir = PatrolRow.resolveFromRepoRoot(PATROL_SOURCE_DIR);
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path f : files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().endsWith("Test.java")).toList()) {
                java.util.regex.Matcher m = literal.matcher(java.nio.file.Files.readString(f));
                while (m.find()) {
                    found.add(m.group(1));
                }
            }
        }
        assertThat(found).as("巡回の本体のソースに現れる違反型").isNotEmpty().contains("DELEGATED_AUTHOR_PATH", "UNAUTH_2XX");
        assertThat(INVARIANTS).as("PatrolEngine.INVARIANTS が巡回の本体の違反型をすべて含む").containsAll(found);
        // 逆向き: 既知一覧にあって本体のどこにも現れない名前（消し忘れ）も無い
        assertThat(found).as("PatrolEngine.INVARIANTS の名前がすべて本体に現れる").containsAll(INVARIANTS);
    }

    @Test
    @DisplayName("未登録の違反型の違反・網羅は作れない（登録漏れは出た時点で例外になり、巡回が赤になる）")
    void 未登録の違反型は作れない() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new PatrolEngine.Violation("GET", "/x", PatrolEngine.Subject.ADMIN,
                "NEW_UNREGISTERED_2XX", "e")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未登録の違反型");
        PatrolEngine.Result r = new PatrolEngine.Result();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> r.target("NEW_UNREGISTERED_2XX"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> r.skip("NEW_UNREGISTERED_2XX", "理由"))
                .isInstanceOf(IllegalArgumentException.class);
        for (String inv : INVARIANTS) {
            new PatrolEngine.Violation("GET", "/x", PatrolEngine.Subject.ADMIN, inv, "e");
        }
    }
}
