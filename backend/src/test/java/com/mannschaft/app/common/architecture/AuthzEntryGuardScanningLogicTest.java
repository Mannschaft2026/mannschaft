package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.AuthzEntryGuardScanning.ScopeIn;
import com.mannschaft.app.common.architecture.fixtures.authzentry.EntryGuardCompliantController;
import com.mannschaft.app.common.architecture.fixtures.authzentry.EntryGuardRogueController;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可の入口の番人 G2・G3（CMP-261216-0851）の走査ロジックの陽性・陰性の対照。
 * 合成の違反 Controller は検出され、違反しない Controller は検出されないことを確かめる
 * （違反 0 件は番人が動いている証明にならないため、走査自体をここで検査する）。
 */
@DisplayName("CMP-261216-0851 認可の入口の番人 G2・G3 の走査ロジック（陽性・陰性）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class AuthzEntryGuardScanningLogicTest {

    private static final String ROGUE = EntryGuardRogueController.class.getName();
    private static final String COMPLIANT = EntryGuardCompliantController.class.getName();

    private final JavaClasses fixtures = new ClassFileImporter()
            .importClasses(EntryGuardRogueController.class, EntryGuardCompliantController.class);

    @Test
    @DisplayName("G2 陽性: スコープ種別を String で受けるハンドラは、注釈の名前でも引数名でも検出される")
    void g2違反を検出する() {
        assertThat(AuthzEntryGuardScanning.scopeTypeStringHandlers(fixtures, null))
                .contains(ROGUE + "#byQuery", ROGUE + "#byPath");
    }

    @Test
    @DisplayName("G2 陰性: enum・Long 受け、スコープ種別と無関係な String、ハンドラでない補助メソッドは検出されない")
    void g2違反しないものは検出しない() {
        assertThat(AuthzEntryGuardScanning.scopeTypeStringHandlers(fixtures, null))
                .doesNotContain(ROGUE + "#resolveInLambda")
                .noneMatch(k -> k.startsWith(COMPLIANT + "#"));
    }

    @Test
    @DisplayName("G3 陽性: ラムダ内の slug 解決も外側のハンドラ名で検出される")
    void g3違反を検出する() {
        assertThat(AuthzEntryGuardScanning.controllerResolverCalls(fixtures, null))
                .containsExactly(ROGUE + "#resolveInLambda");
    }

    @Test
    @DisplayName("G3 陰性: 解決メソッド以外の TeamService 呼び出しは検出されない")
    void g3違反しないものは検出しない() {
        assertThat(AuthzEntryGuardScanning.controllerResolverCalls(fixtures, null))
                .noneMatch(k -> k.startsWith(COMPLIANT + "#"));
    }

    @Test
    @DisplayName("範囲外のパッケージの Controller は走査されない（scope-in.txt の範囲内だけ）")
    void 範囲外は走査しない() {
        ScopeIn outOfScope = AuthzEntryGuardScanning.parseScopeIn(List.of("team # 範囲内", "", "# コメント"));
        assertThat(AuthzEntryGuardScanning.scopeTypeStringHandlers(fixtures, outOfScope)).isEmpty();
        assertThat(AuthzEntryGuardScanning.controllerResolverCalls(fixtures, outOfScope)).isEmpty();

        ScopeIn inScope = AuthzEntryGuardScanning.parseScopeIn(List.of("common"));
        assertThat(AuthzEntryGuardScanning.controllerResolverCalls(fixtures, inScope)).hasSize(1);
    }

    @Test
    @DisplayName("scope-in.txt の / を含む行（Controller 単位の例外）は、そのクラスだけを範囲内にする")
    void controller単位の例外() {
        ScopeIn scope = AuthzEntryGuardScanning.parseScopeIn(List.of(
                "common/architecture/fixtures/authzentry/EntryGuardRogueController.java"));
        assertThat(AuthzEntryGuardScanning.controllerResolverCalls(fixtures, scope)).hasSize(1);
        assertThat(scope.contains(COMPLIANT)).isFalse();
    }

    @Test
    @DisplayName("凍結一覧との突き合わせ: 一覧に無い違反は新規、一覧にあって実在しない行は陳腐")
    void 凍結一覧の判定() {
        Set<String> actual = Set.of("a.B#x", "a.B#y");
        assertThat(AuthzEntryGuardScanning.newViolations(actual, Set.of("a.B#x"))).containsExactly("a.B#y");
        assertThat(AuthzEntryGuardScanning.newViolations(actual, actual)).isEmpty();
        assertThat(AuthzEntryGuardScanning.staleEntries(actual, Set.of("a.B#x", "a.B#gone"))).containsExactly("a.B#gone");
        assertThat(AuthzEntryGuardScanning.staleEntries(actual, actual)).isEmpty();
    }

    @Test
    @DisplayName("名前の正規化: scope_type / scopeType / scope-type は同じ、sortType は別")
    void 名前の正規化() {
        assertThat(AuthzEntryGuardScanning.SCOPE_TYPE_NAMES)
                .contains(AuthzEntryGuardScanning.normalize("scope_type"))
                .contains(AuthzEntryGuardScanning.normalize("scopeType"))
                .contains(AuthzEntryGuardScanning.normalize("scope-type"))
                .doesNotContain(AuthzEntryGuardScanning.normalize("sortType"));
    }
}
