package com.mannschaft.app.role;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人（陣 A4-7 T3a・S5d・AC-16・AC-17）: 範囲内のパッケージが参照する<b>範囲外の権限名</b>を、陣立て書 §3 の凍結表と完全一致させる。
 *
 * <ul>
 *   <li>範囲内のパッケージ（{@code docs/features/early_release/scope-in.txt}）の main ソースから、コメントを除いた文字列リテラルのうち
 *       {@link PermissionExtendedScope#OUT_OF_SCOPE} に当たるものを「ファイル: 権限名」で集め、{@link #FROZEN} と比べる。
 *       増えたら赤（範囲内の API が範囲外の権限で認可するようになった＝閉鎖中の実効を見直す必要がある）。減ったら凍結表を縮める。</li>
 *   <li>既定権限への戻り（B の例外）の前提: MEMBER の上限にある範囲外権限（{@code MANAGE_FILES}・{@code VIEW_OWN_HOURLY_RATE}）は、
 *       範囲内では<b>認可の判定に使われていない</b>（参照は定義の 1 か所だけ）。崩れたら赤になり、例外の許容を見直す。</li>
 * </ul>
 * <p>分類表そのもの（{@code role/PermissionExtendedScope.java}）は走査から外す。</p>
 */
@DisplayName("範囲内が参照する範囲外の権限名の凍結表（A4-7 T3a / S5d）")
class PermissionExtendedScopeUsageGuardTest {

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final Path APP_ROOT = Paths.get("backend/src/main/java/com/mannschaft/app");
    private static final String TABLE_ITSELF = "role/PermissionExtendedScope.java";

    /** 範囲内での参照（ファイル: 権限名）と、閉鎖中の実効（陣立て書 §3）。 */
    private static final Set<String> FROZEN = Set.of(
            // 実効あり: PATCH /teams/{slug}/shift-settings の認可。既存の保持者はそのまま（A）、新規は拒否（B）。API の扱いは別起票
            "team/controller/TeamShiftSettingsController.java: MANAGE_SHIFTS",
            // 実効あり: 予約件数の対象判定（閉鎖判定なし）。別起票
            "admin/service/AdminBusinessAlertService.java: MANAGE_RESERVATIONS",
            // 実効なし（先に閉鎖）
            "dashboard/service/AdminLensSummaryFacade.java: BUDGET_VIEW",
            "dashboard/service/AdminLensSummaryFacade.java: TEAM_BUDGET_VIEW",
            // 付与の守り（課金権限ガード）。認可の実効ではない
            "role/security/BillingPermissionGroupGuard.java: MANAGE_TEAM_BILLING",
            "role/security/BillingPermissionGroupGuard.java: MANAGE_ORGANIZATION_BILLING",
            // ADMIN 専用の一覧（グループへの付与の守り）。認可の実効ではない
            "role/service/PermissionGroupService.java: SEND_PAID_TIMELINE",
            "role/service/PermissionGroupService.java: VIEW_TIMELINE_COST",
            "role/service/PermissionGroupService.java: MANAGE_RECRUITMENT_PENALTIES",
            "role/service/PermissionGroupService.java: RECEIPT_MANAGE",
            // 既定権限の定義（画面と保存の対象）。認可の判定ではない
            "role/service/MemberDefaultPermissionService.java: MANAGE_FILES",
            // 範囲外機能（shiftbudget）の通知の宛先解決を権限所有側（role）で行う委譲（#6032 で shiftbudget から移設）。
            // 呼び出し元は shiftbudget（範囲外・画面と API は閉鎖）だけで、範囲内の API の認可判定ではない。
            // 宛先は既存の保持者（A）に限られ、新規付与は閉鎖中に拒否される（B）ので、閉鎖の抜け道にならない
            "role/api/ShiftBudgetThresholdRecipientsApi.java: BUDGET_ADMIN",
            "role/fanout/OrganizationBudgetAdminsFanoutRecipientSource.java: BUDGET_ADMIN",
            // 担当スタッフの判定（CMP-261216-1048）。呼び出し元は ScopeContentAccessGate の isActiveTeamStaff /
            // filterActiveTeamStaff / listActiveTeamStaffIds 経由のカルテ（chart）とサービス記録（service）だけで、
            // どちらも範囲外（画面と API は閉鎖）。範囲内の API の認可判定ではないので、閉鎖の抜け道にならない
            "common/TeamRecipientAccessQuery.java: SERVE_AS_STAFF");

    /** MEMBER の上限にある範囲外権限（既定への戻りがある。陣立て書 §2-4 B の例外）。 */
    private static final Set<String> MEMBER_CEILING_OUT_OF_SCOPE = Set.of("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE");

    /** MEMBER の上限にある範囲外権限を範囲内で参照してよいファイル（定義だけ。認可の判定はしない）。 */
    private static final Set<String> MEMBER_CEILING_DEFINITION_ONLY = Set.of(
            "role/service/MemberDefaultPermissionService.java");

    /** 文字列リテラル。所有量指定子で書く（長い文字列で正規表現の再帰が深くなり StackOverflowError になるのを防ぐ）。 */
    private static final Pattern STRING_LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]++|\\\\.)*+)\"");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

    @Test
    @DisplayName("範囲内のパッケージが参照する範囲外の権限名が、凍結表と完全一致する（増えたら赤）")
    void 範囲内の参照は凍結表と一致する() {
        assertThat(scanInScopeReferences())
                .as("範囲内で範囲外の権限名を参照する箇所。増えたら閉鎖中の実効を確かめ、陣立て書 §3 と FROZEN を更新する")
                .containsExactlyInAnyOrderElementsOf(FROZEN);
    }

    @Test
    @DisplayName("MEMBER の上限にある範囲外権限（MANAGE_FILES・VIEW_OWN_HOURLY_RATE）は、範囲内で認可の判定に使われていない（AC-17）")
    void MEMBERの上限の範囲外権限は範囲内で判定に使われない() {
        Set<String> files = scanInScopeReferences().stream()
                .filter(entry -> MEMBER_CEILING_OUT_OF_SCOPE.contains(entry.substring(entry.indexOf(": ") + 2)))
                .map(entry -> entry.substring(0, entry.indexOf(": ")))
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(files)
                .as("既定への戻りを許容する前提（範囲内で効かない）が崩れていない。崩れたら B の例外を見直す")
                .isSubsetOf(MEMBER_CEILING_DEFINITION_ONLY);
    }

    @Test
    @DisplayName("検出器の負例・正例: コメント中の名前は数えず、コードの文字列リテラルは数える（常に空を返す検出器で通る状態の防止）")
    void 検出器はコメントを除きリテラルを数える() {
        String source = """
                class X {
                    // "MANAGE_SHIFTS" はコメント
                    /* "MANAGE_FILES" もコメント */
                    String p = "MANAGE_RESERVATIONS";
                    String q = "MANAGE_SCHEDULES";
                }
                """;
        assertThat(outOfScopeLiterals(source)).containsExactly("MANAGE_RESERVATIONS");
    }

    @Test
    @DisplayName("分類表: 範囲内と範囲外は重ならない")
    void 分類表は重ならない() {
        assertThat(PermissionExtendedScope.IN_SCOPE).doesNotContainAnyElementsOf(PermissionExtendedScope.OUT_OF_SCOPE);
        assertThat(PermissionExtendedScope.OUT_OF_SCOPE).contains(PermissionExtendedScope.MEMBER_DEFAULT_OUT_OF_SCOPE);
        assertThat(PermissionExtendedScope.OUT_OF_SCOPE).containsAll(MEMBER_CEILING_OUT_OF_SCOPE);
    }

    private static Set<String> scanInScopeReferences() {
        ScopeIn scopeIn = readScopeIn();
        Path root = resolve(APP_ROOT);
        assertThat(root).as("main ソースの根 %s", APP_ROOT).isDirectory();
        Set<String> found = new TreeSet<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                String rel = root.relativize(file).toString().replace('\\', '/');
                String top = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : "";
                if (rel.equals(TABLE_ITSELF) || !(scopeIn.packages().contains(top) || scopeIn.files().contains(rel))) {
                    continue;
                }
                for (String name : outOfScopeLiterals(Files.readString(file, StandardCharsets.UTF_8))) {
                    found.add(rel + ": " + name);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return found;
    }

    private static Set<String> outOfScopeLiterals(String source) {
        String code = LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(source).replaceAll("")).replaceAll("");
        Set<String> names = new TreeSet<>();
        Matcher m = STRING_LITERAL.matcher(code);
        while (m.find()) {
            if (PermissionExtendedScope.isOutOfScope(m.group(1))) {
                names.add(m.group(1));
            }
        }
        return names;
    }

    private record ScopeIn(Set<String> packages, Set<String> files) {
    }

    private static ScopeIn readScopeIn() {
        Path path = resolve(SCOPE_IN);
        assertThat(path).as("範囲の正本 %s", SCOPE_IN).exists();
        try {
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                    .map(line -> line.contains("#") ? line.substring(0, line.indexOf('#')) : line)
                    .map(String::trim).filter(line -> !line.isEmpty())
                    .map(line -> line.split("\\s+")[0]).toList();
            Map<Boolean, Set<String>> split = lines.stream()
                    .collect(Collectors.partitioningBy(line -> line.contains("/"), Collectors.toSet()));
            return new ScopeIn(split.get(false), split.get(true));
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
