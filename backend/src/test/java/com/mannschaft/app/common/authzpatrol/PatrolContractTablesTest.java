package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主体隊の契約表（試験資源）と分類台帳の突き合わせ（戦役 CMP-261216-0851 第2段）。
 *
 * <p>委譲の契約表 {@code delegated_contracts.tsv}（契約隊 §1.4 の 115 行）と、子資源の存在秘匿の要否表
 * {@code child_existence_contracts.tsv}（契約隊 §3.7）が、分類台帳 {@code docs/security/authz_scope_in_classification.tsv} とずれたら赤にする
 * （分類台帳に行が増えても契約表が追従しないと、DELEGATED の行が黙って「権限なし DEPUTY は拒否」の既定で巡回される）。
 * 子資源の要否表は両方向で照合する（要否表 → 分類台帳と、分類台帳で資源 ID 変数を持つ行 → 要否表。Codex 検分の指摘4）。</p>
 */
@Tag("authz-patrol")
@DisplayName("主体隊の契約表が分類台帳と一致する")
class PatrolContractTablesTest {

    @Test
    @DisplayName("分類台帳の DELEGATED 行（運営専用を除く）と委譲の契約表の行が一対一")
    void 委譲の契約表() throws IOException {
        Set<String> delegated = PatrolRow.loadClassification().stream()
                .filter(r -> "DELEGATED".equals(r.classification()) && !r.sysAdminOnly())
                .map(PatrolRow::key).collect(Collectors.toCollection(TreeSet::new));
        Set<String> table = PatrolDelegations.standard().all().stream()
                .map(d -> d.method() + "\t" + d.path()).collect(Collectors.toCollection(TreeSet::new));
        assertThat(table).as("契約表にあって分類台帳の DELEGATED に無い行").isSubsetOf(delegated);
        assertThat(delegated).as("分類台帳の DELEGATED にあって契約表に無い行（契約表へ足す）").isSubsetOf(table);
        assertThat(PatrolDelegations.standard().allPermissions()).as("委譲 DEPUTY に付ける権限名").isNotEmpty();
    }

    @Test
    @DisplayName("子資源の要否表の行は、分類台帳に同じ区分で載っている")
    void 子資源の要否表() throws IOException {
        Map<String, PatrolRow> rows = PatrolRow.loadClassification().stream()
                .collect(Collectors.toMap(PatrolRow::key, Function.identity()));
        for (PatrolChildContracts.Child c : PatrolChildContracts.standard().all()) {
            PatrolRow row = rows.get(c.method() + "\t" + c.path());
            assertThat(row).as("分類台帳に無い: %s %s", c.method(), c.path()).isNotNull();
            assertThat(row.classification()).as("区分: %s %s", c.method(), c.path()).isEqualTo(c.classification());
        }
    }

    @Test
    @DisplayName("逆方向: 分類台帳で資源 ID 変数を持つ行は、すべて子資源の要否表に載っている（登録漏れは赤）。資源変数の列も一致する")
    void 子資源の要否表の登録漏れ() throws IOException {
        List<PatrolRow> classification = PatrolRow.loadClassification();
        PatrolChildContracts table = PatrolChildContracts.standard();
        assertThat(table.unregistered(classification)).as("分類台帳で資源 ID 変数を持つのに要否表に無い行（要否表へ足す）").isEmpty();
        for (PatrolRow row : classification) {
            PatrolChildContracts.Child c = table.of(row);
            if (c != null) {
                assertThat(c.var()).as("資源変数: %s", row.key()).isEqualTo(String.join(",", PatrolChildContracts.resourceVars(row.path())));
            }
        }
        // 表の行数は、分類台帳で資源 ID 変数を持つ行数と一致する（正本 §3.2 の 451 行）
        long withResource = classification.stream().filter(r -> !PatrolChildContracts.resourceVars(r.path()).isEmpty()).count();
        assertThat(table.all()).hasSize((int) withResource);
    }

    @Test
    @DisplayName("登録漏れの検出の対照: 要否表から 1 行抜くと検出し（陽性）、資源 ID 変数を持たない行は求めない（陰性）")
    void 登録漏れの検出の対照() {
        PatrolRow child = new PatrolRow("GET", "/api/v1/teams/{teamId}/items/{itemId}", "x.Y#z", "SCOPE_MEMBER", "PATH", "X", "r");
        PatrolRow scopeOnly = new PatrolRow("GET", "/api/v1/teams/{id}/settings", "x.Y#z", "ADMIN", "PATH", "X", "r");
        PatrolRow generic = new PatrolRow("GET", "/api/v1/{scopeType}/{scopeId}/things", "x.Y#z", "SCOPE_MEMBER", "PATH", "X", "r");
        PatrolChildContracts empty = PatrolChildContracts.of(List.of());
        assertThat(empty.unregistered(List.of(child, scopeOnly, generic))).as("陽性: 資源 ID 変数を持つ行が表に無い")
                .containsExactly(child.key());
        PatrolChildContracts full = PatrolChildContracts.of(List.of(new PatrolChildContracts.Child("GET", child.path(), "SCOPE_MEMBER",
                "itemId", "合成", PatrolChildContracts.Required.REQUIRED)));
        assertThat(full.unregistered(List.of(child, scopeOnly, generic))).as("陰性: 載っていれば・資源 ID 変数が無ければ求めない").isEmpty();
        assertThat(PatrolChildContracts.resourceVars("/api/v1/organizations/{id}/members/{memberId}/notes/{noteId}"))
                .containsExactly("memberId", "noteId");
        assertThat(PatrolChildContracts.resourceVars("/api/v1/teams/{teamPublicId}/schedules")).isEmpty();
    }
}
