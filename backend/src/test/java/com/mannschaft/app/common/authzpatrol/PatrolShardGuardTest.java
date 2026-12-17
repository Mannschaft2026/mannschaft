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
    private static final Set<String> INVARIANTS = Set.of("UNAUTH_2XX", "OUTSIDER_2XX", "CROSS_TENANT_ADMIN_2XX",
            "MEMBER_ON_ADMIN_2XX", "NON_SYSADMIN_2XX", "SERVER_5XX", "EXISTENCE_HIDING", "TYPE_CONFUSION_2XX", "WRITE_ROWS_CHANGED",
            "WRITE_STATE_CHANGED",
            // 第2段・主体隊（CMP-261216-0851）
            "SUPPORTER_ON_ADMIN_2XX", "GUEST_ON_ADMIN_2XX", "DEPUTY_WITHOUT_PERMISSION_2XX", "CHILD_EXISTENCE_HIDING",
            "CHILD_CROSS_TENANT", "CONTRACT_DENY_2XX", "CONTRACT_ALLOW_DENIED");
    private static final Set<String> SUBJECTS = Set.of("UNAUTH", "OUTSIDER", "MEMBER", "ADMIN", "CROSS_TENANT_ADMIN",
            "CONFUSION_TEAM_ADMIN", "CONFUSION_ORG_ADMIN", "SUPPORTER", "GUEST", "DEPUTY_ADMIN", "DEPUTY_ADMIN_DELEGATED", "-");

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
}
