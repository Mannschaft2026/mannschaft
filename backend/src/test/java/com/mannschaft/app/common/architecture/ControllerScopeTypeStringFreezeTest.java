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
 * 認可の入口の番人 G2（CMP-261216-0851）: スコープ種別を文字列で受け取る Controller ハンドラの凍結（ラチェット）。
 *
 * <p>検出条件は {@link AuthzEntryGuardScanning} の Javadoc（G2）を参照。要約: 先行リリース範囲内の
 * {@code @RestController} のハンドラが、{@code String} の {@code @RequestParam}/{@code @PathVariable} で
 * スコープ種別（リクエスト名が scope_type / scopeType / scope-type / scope_kind / scope）を受けている箇所。</p>
 *
 * <p>凍結一覧 {@code authz_entry_guard/g2_scope_type_string_params.txt}（1 行 1 件 {@code FQCN#メソッド名}）と突き合わせる。
 * 一覧に無い違反は赤（増やさない）、一覧にあって実在しない行も赤（直したら消す）。ArchUnit の凍結ストア
 * （{@code archunit_store}）は使わず、本テストは一覧を読むだけで書き換えない。
 * 一覧の更新手順は {@code docs/security/authz_entry_guards_g2_g3.md}。</p>
 */
@DisplayName("CMP-261216-0851 G2 スコープ種別を String で受ける Controller の凍結")
@Tag(ArchUnitTestTag.ARCHUNIT)
class ControllerScopeTypeStringFreezeTest {

    static final Path FROZEN = Paths.get("src", "test", "resources", "authz_entry_guard", "g2_scope_type_string_params.txt");

    @Test
    @DisplayName("凍結一覧に無い（新規の）スコープ種別 String 受けが無い")
    void 新規の違反が無い() {
        Set<String> violations = AuthzEntryGuardScanning.newViolations(actual(), AuthzEntryGuardScanning.readFrozen(FROZEN));
        assertThat(violations)
                .as("凍結一覧に無い、スコープ種別を String で受ける Controller ハンドラ。一覧へ足してはならない。"
                        + "種別は enum（ScopeType 等）の型付き引数で受けるか、スコープをパス変数 teams/{id}・organizations/{id} に"
                        + "分けて ScopeSlugIdConverter 経由で受けること（docs/security/authz_entry_guards_g2_g3.md）")
                .isEmpty();
    }

    @Test
    @DisplayName("凍結一覧に消し忘れの行が無い（直したら一覧から消す）")
    void 陳腐行が無い() {
        Set<String> stale = AuthzEntryGuardScanning.staleEntries(actual(), AuthzEntryGuardScanning.readFrozen(FROZEN));
        assertThat(stale)
                .as("凍結一覧にあるが、もう実在しない行（直した、または改名した）。g2_scope_type_string_params.txt から削除すること")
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
                "# CMP-261216-0851 G2 凍結一覧（ControllerScopeTypeStringFreezeTest）",
                "# スコープ種別を String の @RequestParam/@PathVariable で受ける Controller ハンドラ。1 行 1 件 FQCN#メソッド名。",
                "# 行を足してはならない。直したら該当行を消す。詳細: docs/security/authz_entry_guards_g2_g3.md"));
        lines.addAll(AuthzEntryGuardScanning.sorted(actual()));
        Files.write(FROZEN, lines, StandardCharsets.UTF_8);
    }

    private static Set<String> actual() {
        return AuthzEntryGuardScanning.scopeTypeStringHandlers(
                ProductionClasses.get(), AuthzEntryGuardScanning.readScopeIn());
    }
}
