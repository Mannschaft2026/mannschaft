package com.mannschaft.app.payment;

import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.event.MembershipNotificationLinks;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1520 ALC-1: 会費通知の遷移先（{@link MembershipNotificationLinks}）が FE のページに実在すること。
 *
 * <p>通知の {@code actionUrl} が FE に無いページ（404）を指す事故を、FE の {@code frontend/app/pages} の
 * ファイル配置（Nuxt のファイルベースルーティング）と突き合わせて機械的に防ぐ。{@code {slug}} は
 * 動的セグメント {@code [slug]} に対応する。</p>
 */
@DisplayName("会費通知の遷移先が FE に実在する（CMP-261203-1520・ALC-1）")
class MembershipNotificationLinksTest {

    private static Path pagesDir() {
        // Gradle のテストは backend/ を作業ディレクトリに実行する。リポジトリ直下から実行された場合も拾う。
        for (String candidate : List.of("../frontend/app/pages", "frontend/app/pages")) {
            Path dir = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isDirectory(dir)) {
                return dir;
            }
        }
        throw new AssertionError("FE のページ一覧（frontend/app/pages）が見つからない。リポジトリ全体をチェックアウトして実行すること");
    }

    /** Nuxt のルート（{@code /a/{slug}/b}）が pages 配下の .vue（または index.vue）として存在するか。 */
    private static boolean pageExists(String route) {
        String relative = route.replaceFirst("^/", "").replace("{slug}", "[slug]");
        Path base = pagesDir().resolve(relative);
        return Files.isRegularFile(Path.of(base + ".vue")) || Files.isRegularFile(base.resolve("index.vue"));
    }

    @Test
    @DisplayName("全ての遷移先定数が FE の pages に実在する")
    void 遷移先定数がFEに実在する() {
        assertThat(List.of(
                MembershipNotificationLinks.MY_SUBSCRIPTIONS,
                MembershipNotificationLinks.TEAM_MEMBERS,
                MembershipNotificationLinks.ORG_MEMBERS,
                MembershipNotificationLinks.NOTIFICATIONS))
                .allSatisfy(route -> assertThat(pageExists(route))
                        .as("FE に %s のページが無い（404 になる）", route).isTrue());
    }

    @Test
    @DisplayName("旧: /me/membership-subscriptions は FE に実在しない（この文字列を遷移先にしてはならない）")
    void 旧パスは実在しない() {
        assertThat(pageExists("/me/membership-subscriptions")).isFalse();
    }

    @Test
    @DisplayName("S1: 継続課金一覧は払い手の契約だけなので、払い手でない当事者（保護者払いの子）は通知一覧へ")
    void 契約当事者の遷移先() {
        assertThat(MembershipNotificationLinks.forContractParty(1L, 1L)).isEqualTo("/me/payments/subscriptions");
        assertThat(MembershipNotificationLinks.forContractParty(2L, 1L)).isEqualTo("/notifications");
        assertThat(MembershipNotificationLinks.forContractParty(null, 1L)).isEqualTo("/notifications");
    }

    @Test
    @DisplayName("管理者の遷移先は slug を埋め、slug が無ければ通知一覧へ退避する")
    void 管理者の遷移先() {
        assertThat(MembershipNotificationLinks.adminMembers(ScopeKind.TEAM, "sakura-fc"))
                .isEqualTo("/teams/sakura-fc/members");
        assertThat(MembershipNotificationLinks.adminMembers(ScopeKind.ORG, "kita-assoc"))
                .isEqualTo("/organizations/kita-assoc/members");
        assertThat(MembershipNotificationLinks.adminMembers(ScopeKind.TEAM, null)).isEqualTo("/notifications");
        assertThat(MembershipNotificationLinks.adminMembers(ScopeKind.ORG, " ")).isEqualTo("/notifications");
        assertThat(MembershipNotificationLinks.adminMembers(null, "x")).isEqualTo("/notifications");
    }
}
