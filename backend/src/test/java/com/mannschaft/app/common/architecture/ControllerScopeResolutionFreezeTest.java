package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可の入口の番人 G3（CMP-261216-0851）: Controller での slug／スコープID の手動解決の凍結（ラチェット）。
 *
 * <p>検出条件は {@link AuthzEntryGuardScanning} の Javadoc（G3）を参照。要約: 先行リリース範囲内の
 * {@code @RestController} が、{@link AuthzEntryGuardScanning#RESOLVERS} の解決メソッド（{@code TeamService#resolveTeamId}・
 * {@code OrganizationService#resolveOrgId}・各 ScopeIdResolver 等）を直接呼んでいる箇所。</p>
 *
 * <p>凍結一覧 {@code authz_entry_guard/g3_controller_scope_resolution_calls.txt}（1 行 1 件 {@code FQCN#メソッド名}）と突き合わせる。
 * 一覧に無い違反は赤（増やさない）、一覧にあって実在しない行も赤（直したら消す）。ArchUnit の凍結ストア
 * （{@code archunit_store}）は使わず、本テストは一覧を読むだけで書き換えない。
 * 一覧の更新手順は {@code docs/security/authz_entry_guards_g2_g3.md}。</p>
 */
@DisplayName("CMP-261216-0851 G3 Controller での slug・スコープID の手動解決の凍結")
@Tag(ArchUnitTestTag.ARCHUNIT)
class ControllerScopeResolutionFreezeTest {

    static final Path FROZEN = Paths.get("src", "test", "resources", "authz_entry_guard", "g3_controller_scope_resolution_calls.txt");

    @Test
    @DisplayName("凍結一覧に無い（新規の）手動解決が無い")
    void 新規の違反が無い() {
        Set<String> violations = AuthzEntryGuardScanning.newViolations(actual(), AuthzEntryGuardScanning.readFrozen(FROZEN));
        assertThat(violations)
                .as("凍結一覧に無い、Controller での slug／スコープIDの手動解決。一覧へ足してはならない。"
                        + "スコープは @PathVariable Long（teams/{teamId}・organizations/{orgId}）で受けて ScopeSlugIdConverter に"
                        + "解決させること（docs/security/authz_entry_guards_g2_g3.md）")
                .isEmpty();
    }

    @Test
    @DisplayName("凍結一覧に消し忘れの行が無い（直したら一覧から消す）")
    void 陳腐行が無い() {
        Set<String> stale = AuthzEntryGuardScanning.staleEntries(actual(), AuthzEntryGuardScanning.readFrozen(FROZEN));
        assertThat(stale)
                .as("凍結一覧にあるが、もう実在しない行（直した、または改名した）。g3_controller_scope_resolution_calls.txt から削除すること")
                .isEmpty();
    }

    @Test
    @DisplayName("走査そのものが機能している（凍結一覧が空でなく、本番の走査で検出される）")
    void 走査が機能している() {
        assertThat(AuthzEntryGuardScanning.readFrozen(FROZEN)).as("凍結一覧").isNotEmpty();
        assertThat(actual()).as("本番の走査結果（0 件なら走査が壊れている）").isNotEmpty();
    }

    @Test
    @DisplayName("再生成（AUTHZ_ENTRY_GUARD_REGENERATE=1 のときだけ。初期生成専用）")
    void 凍結一覧を書き出す() throws IOException {
        Assumptions.assumeTrue("1".equals(System.getenv("AUTHZ_ENTRY_GUARD_REGENERATE")));
        List<String> lines = new ArrayList<>(List.of(
                "# CMP-261216-0851 G3 凍結一覧（ControllerScopeResolutionFreezeTest）",
                "# slug／スコープID を手動解決する（resolveTeamId 等を直接呼ぶ）Controller のメソッド。1 行 1 件 FQCN#メソッド名。",
                "# 行を足してはならない。直したら該当行を消す。詳細: docs/security/authz_entry_guards_g2_g3.md"));
        lines.addAll(AuthzEntryGuardScanning.sorted(actual()));
        Files.write(FROZEN, lines, StandardCharsets.UTF_8);
    }

    private static Set<String> actual() {
        return AuthzEntryGuardScanning.controllerResolverCalls(
                ProductionClasses.get(), AuthzEntryGuardScanning.readScopeIn());
    }
}
