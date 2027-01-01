package com.mannschaft.app.role;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261004-1940 AC-6（2026-12-28 マスター御裁可①②）: 最後の管理者の拒否は実装どおり 409 {@code ROLE_004} で、設計書の現行本文に
 * 422・403 の記述を残さない。案内文は裁可した文言にそろえ、存在しない「削除」の操作は案内しない。
 *
 * <p>対象は現行本文だけ。変更履歴（{@code 04_security_operations.md} の「最後のADMIN保護（422）」など）は書き換えない。
 * 2FA 未設定（422）・応援者の {@code /me}（422 ROLE_015）は別の判定なので残す（消し過ぎの検出）。</p>
 */
@DisplayName("CMP-261004-1940 AC-6 設計書の最後の管理者の応答は 409 ROLE_004")
class LastAdminStatusDocGuardTest {

    private static final Path F012 = Path.of("../docs/features/F01.2_org_team_member_role");
    private static final Path BUSINESS_LOGIC = F012.resolve("03_business_logic.md");
    private static final Path API_DESIGN = F012.resolve("02_api_design.md");
    private static final Path MEMBERSHIP_BASIS = Path.of("../docs/features/F00.5_membership_basis.md");

    /** マスター御裁可（2026-12-28）の案内文。 */
    static final String APPROVED_GUIDANCE = "最後の管理者は退出・除名・ロール変更ができません。"
            + "メンバー画面でオーナー委譲の状況を確認し、他のメンバーに引き継いでください。"
            + "他にメンバーがいない場合は、先に招待してください。";

    private static final Pattern LAST_ADMIN_WORDS = Pattern.compile("最後の管理者|最後のADMIN|最後の ADMIN|唯一の ADMIN|唯一のADMIN|唯一の管理者");
    private static final Pattern REMOVE_OR_DEMOTE_422 = Pattern.compile("(降格|除名|退会)を\\s*422");

    @Test
    @DisplayName("F01.2 03: 最後の管理者の降格・除名・退会を 422 とする行（チーム・組織・退会のエラー表・規則 B の注記）が残らない")
    void businessLogicHasNo422ForLastAdmin() throws IOException {
        List<String> offending = new ArrayList<>();
        List<String> lines = Files.readAllLines(BUSINESS_LOGIC, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            boolean lastAdmin422 = LAST_ADMIN_WORDS.matcher(line).find() && line.contains("422");
            if (lastAdmin422 || REMOVE_OR_DEMOTE_422.matcher(line).find()) {
                offending.add((i + 1) + ": " + line.trim());
            }
        }
        assertThat(offending).as("最後の管理者の拒否は 409 ROLE_004（03_business_logic.md）").isEmpty();
    }

    @Test
    @DisplayName("F01.2 03: 最後の管理者の 409 ROLE_004 を明記し、2FA 未設定の 422・応援者の /me の 422 ROLE_015 は残す")
    void businessLogicStates409AndKeepsOther422() throws IOException {
        String text = Files.readString(BUSINESS_LOGIC, StandardCharsets.UTF_8);
        assertThat(text).contains("409");
        assertThat(lineContainingAll(text, "ROLE_004", "409")).as("ROLE_004 を 409 とする行").isNotNull();
        assertThat(text).as("2FA 未設定の 422 は別の判定").contains("ADMIN ロールには2FA設定が必要です");
        assertThat(lineContainingAll(text, "422", "ROLE_015")).as("応援者の /me は 422 ROLE_015 のまま").isNotNull();
    }

    @Test
    @DisplayName("F01.2 03: 退会の案内は裁可した文言で、存在しない「チーム・組織の削除」を案内しない")
    void businessLogicUsesApprovedGuidance() throws IOException {
        String text = Files.readString(BUSINESS_LOGIC, StandardCharsets.UTF_8);
        assertThat(text).contains(APPROVED_GUIDANCE);
        assertThat(text).doesNotContain("チームを削除してください").doesNotContain("組織を削除してください");
        assertThat(text).as("退会のエラー表の「先に昇格または削除を促す」").doesNotContain("先に昇格または削除を促す");
    }

    @Test
    @DisplayName("F01.2 02: 409 ROLE_004 のエラー行が退会（DELETE /me）を含む")
    void apiDesignErrorRowCoversLeave() throws IOException {
        String text = Files.readString(API_DESIGN, StandardCharsets.UTF_8);
        String row = lineContainingAll(text, "| 409 |", "`ROLE_004`");
        assertThat(row).as("02_api_design.md の 409 ROLE_004 の行").isNotNull();
        assertThat(row).as("退会を含む: " + row).containsAnyOf("退会", "退出");
    }

    @Test
    @DisplayName("F00.5: MEMBERSHIP_LAST_ADMIN_BLOCKED のエラー表は 409（403 の矛盾を残さない）")
    void membershipBasisErrorTableIs409() throws IOException {
        String text = Files.readString(MEMBERSHIP_BASIS, StandardCharsets.UTF_8);
        List<String> rows = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.contains("`MEMBERSHIP_LAST_ADMIN_BLOCKED`") && line.trim().startsWith("|")) {
                rows.add(line.trim());
            }
        }
        assertThat(rows).as("エラー表の行").isNotEmpty();
        assertThat(rows).allSatisfy(row -> {
            assertThat(row).startsWith("| 409 |");
            assertThat(row).doesNotContain("| 403 |").doesNotContain("| 422 |");
        });
    }

    private static String lineContainingAll(String text, String... needles) {
        for (String line : text.split("\n")) {
            boolean all = true;
            for (String needle : needles) {
                if (!line.contains(needle)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return line;
            }
        }
        return null;
    }
}
