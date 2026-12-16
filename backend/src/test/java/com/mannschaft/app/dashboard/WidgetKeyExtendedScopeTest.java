package com.mannschaft.app.dashboard;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: {@link WidgetKey} の範囲外の印の検査。
 *
 * <p>範囲外の印は「そのウィジェットが属する機能の BE パッケージ」で付ける。印のパッケージが範囲の正本
 * {@code docs/features/early_release/scope-in.txt} の範囲外であり、実在するパッケージであることを確かめる。
 * 範囲外ウィジェットの一覧は PR 本文・設計書と同じ 25 種で固定し、増減は本テストの更新を要する（黙って範囲が動かないように）。
 * 範囲内のウィジェットは所属パッケージ（{@link WidgetKey#getInScopePackage()}）を持ち、それが scope-in.txt の範囲内であることも
 * 確かめる（範囲の正本が動いたときに印の付け漏れ・付け過ぎが赤になる）。</p>
 */
@DisplayName("陣 A3-3: WidgetKey の範囲外の印")
class WidgetKeyExtendedScopeTest {

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final Path APP_ROOT = Paths.get("backend/src/main/java/com/mannschaft/app");

    /**
     * 範囲外ウィジェット（25 種）。管理者レンズの支払・通報（ADMIN_ORG_PAYMENTS / ADMIN_TEAM_REPORTS / ADMIN_ORG_REPORTS）は
     * レンズの描画可否を BE の一覧で返すために置いたキー。TIMETABLE_NOTES は名前に反して FE「クイックメモ」（範囲内の quickmemo の API）に
     * 対応するため範囲内に残す（{@link #クイックメモは範囲内}）。
     */
    private static final Set<WidgetKey> EXPECTED_EXTENDED = EnumSet.of(
            WidgetKey.PERFORMANCE_SUMMARY, WidgetKey.BILLING_PERSONAL, WidgetKey.TIMETABLE_TODAY,
            WidgetKey.MY_CORKBOARD, WidgetKey.PERSONAL_EVENT_DISMISSAL_REMINDER,
            WidgetKey.PERSONAL_REFLECTION_TODAY, WidgetKey.PERSONAL_FAVORITES, WidgetKey.RETURN_STAY_PLAN,
            WidgetKey.RECRUITMENT_FEED, WidgetKey.MY_RECRUITMENTS, WidgetKey.VILLAGE_LOBBY_DIGEST,
            WidgetKey.PERSONAL_DINOSAUR_RANCH,
            WidgetKey.TEAM_TOURNAMENT_RECORD, WidgetKey.TEAM_DIVISION_STANDINGS, WidgetKey.TEAM_BILLING,
            WidgetKey.TEAM_PAGE_VIEWS, WidgetKey.TEAM_MATCH_SUMMARY, WidgetKey.ADMIN_TEAM_RESERVATIONS,
            WidgetKey.ADMIN_TEAM_BUDGET, WidgetKey.ADMIN_TEAM_REPORTS,
            WidgetKey.ORG_TOURNAMENT_SUMMARY, WidgetKey.ORG_BILLING, WidgetKey.ADMIN_ORG_BUDGET,
            WidgetKey.ADMIN_ORG_PAYMENTS, WidgetKey.ADMIN_ORG_REPORTS);

    @Test
    @DisplayName("範囲外の印は 25 種で、一覧と一致する")
    void 範囲外の印は固定の一覧と一致する() {
        Set<WidgetKey> marked = Arrays.stream(WidgetKey.values())
                .filter(WidgetKey::isExtendedScope)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(WidgetKey.class)));
        assertThat(marked).containsExactlyInAnyOrderElementsOf(EXPECTED_EXTENDED).hasSize(25);
    }

    @Test
    @DisplayName("印のパッケージは実在し、scope-in.txt の範囲外である")
    void 印のパッケージは範囲外である() {
        Set<String> scopeIn = readScopeInPackages();
        for (WidgetKey key : EXPECTED_EXTENDED) {
            String pkg = key.getExtendedScopePackage();
            assertThat(pkg).as("%s のパッケージ", key).isNotBlank();
            assertThat(scopeIn).as("%s のパッケージ %s は範囲外", key, pkg).doesNotContain(pkg);
            assertThat(resolve(APP_ROOT).resolve(pkg)).as("%s のパッケージ %s が実在する", key, pkg).isDirectory();
        }
    }

    @Test
    @DisplayName("範囲内のウィジェットは所属パッケージを持ち、それは実在し scope-in.txt の範囲内である。範囲外とは排他")
    void 範囲内のパッケージは範囲内である() {
        Set<String> scopeIn = readScopeInPackages();
        for (WidgetKey key : WidgetKey.values()) {
            String in = key.getInScopePackage();
            String out = key.getExtendedScopePackage();
            assertThat(in == null).as("%s は範囲内・範囲外のどちらか一方にだけ属する", key).isNotEqualTo(out == null);
            if (in != null) {
                assertThat(scopeIn).as("%s のパッケージ %s は範囲内", key, in).contains(in);
                assertThat(resolve(APP_ROOT).resolve(in)).as("%s のパッケージ %s が実在する", key, in).isDirectory();
            }
        }
    }

    @Test
    @DisplayName("管理者レンズの範囲外カード（支払・通報・予約・予算）はロール制限のキーとして一覧に載る")
    void 管理者レンズの範囲外カードはロール制限() {
        for (WidgetKey key : EnumSet.of(WidgetKey.ADMIN_ORG_PAYMENTS, WidgetKey.ADMIN_TEAM_REPORTS,
                WidgetKey.ADMIN_ORG_REPORTS, WidgetKey.ADMIN_TEAM_RESERVATIONS, WidgetKey.ADMIN_TEAM_BUDGET,
                WidgetKey.ADMIN_ORG_BUDGET)) {
            assertThat(key.isRoleRestricted()).as("%s はロール制限", key).isTrue();
            assertThat(key.isExtendedScope()).as("%s は範囲外", key).isTrue();
        }
    }

    @Test
    @DisplayName("isAvailable: 範囲外は開いているときだけ、範囲内は常に true")
    void isAvailableは開閉に従う() {
        for (WidgetKey key : WidgetKey.values()) {
            assertThat(key.isAvailable(true)).as("%s（開）", key).isTrue();
            assertThat(key.isAvailable(false)).as("%s（閉）", key).isEqualTo(!EXPECTED_EXTENDED.contains(key));
            assertThat(key.getExtendedScopePackage() == null).isEqualTo(!EXPECTED_EXTENDED.contains(key));
        }
    }

    @Test
    @DisplayName("TIMETABLE_NOTES（FE のクイックメモ＝範囲内の quickmemo）は範囲内")
    void クイックメモは範囲内() {
        assertThat(WidgetKey.TIMETABLE_NOTES.isExtendedScope()).isFalse();
    }

    private static Set<String> readScopeInPackages() {
        Path path = resolve(SCOPE_IN);
        assertThat(path).exists();
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.contains("/"))
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** リポジトリルート基準のパスを、Gradle の作業ディレクトリ（backend/）からでもルートからでも解決する。 */
    private static Path resolve(Path fromRepoRoot) {
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }
}
