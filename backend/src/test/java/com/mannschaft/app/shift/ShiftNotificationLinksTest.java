package com.mannschaft.app.shift;

import com.mannschaft.app.shift.event.ShiftNotificationLinks;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1210: シフト通知の遷移先（{@link ShiftNotificationLinks}）が FE のページに実在すること。
 *
 * <p>通知の {@code actionUrl} が FE に無いページ（404）を指す事故（旧 {@code /shifts/schedules/{id}} と
 * {@code /shifts/swap-requests/{id}}）を、FE の {@code frontend/app/pages} のファイル配置と突き合わせて防ぐ。
 * {@code {slug}} は動的セグメント {@code [slug]} に対応する。</p>
 */
@DisplayName("シフト通知の遷移先が FE に実在する（CMP-261203-1210）")
class ShiftNotificationLinksTest {

    private static Path pagesDir() {
        for (String candidate : List.of("../frontend/app/pages", "frontend/app/pages")) {
            Path dir = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isDirectory(dir)) {
                return dir;
            }
        }
        throw new AssertionError("FE のページ一覧（frontend/app/pages）が見つからない。リポジトリ全体をチェックアウトして実行すること");
    }

    /** Nuxt のルート（{@code /a/{slug}/b?x=y}）が pages 配下の .vue（または index.vue）として存在するか。 */
    private static boolean pageExists(String route) {
        String path = route.split("\\?")[0];
        String relative = path.replaceFirst("^/", "").replace("{slug}", "[slug]")
                .replace("{scheduleId}", "[scheduleId]");
        Path base = pagesDir().resolve(relative);
        return Files.isRegularFile(Path.of(base + ".vue")) || Files.isRegularFile(base.resolve("index.vue"));
    }

    @Test
    @DisplayName("全ての遷移先定数が FE の pages に実在する")
    void 遷移先定数がFEに実在する() {
        assertThat(List.of(
                ShiftNotificationLinks.MY_SHIFT,
                ShiftNotificationLinks.TEAM_SWAPS,
                ShiftNotificationLinks.TEAM_CHANGE_REQUESTS,
                ShiftNotificationLinks.NOTIFICATIONS))
                .allSatisfy(route -> assertThat(pageExists(route))
                        .as("FE に %s のページが無い（404 になる）", route).isTrue());
    }

    @Test
    @DisplayName("組み立て結果も FE の pages に実在する（slug を動的セグメントに戻して照合）")
    void 組み立て結果がFEに実在する() {
        assertThat(pageExists(ShiftNotificationLinks.myShift())).isTrue();
        assertThat(pageExists(ShiftNotificationLinks.swaps("sakura-fc").replace("sakura-fc", "{slug}"))).isTrue();
        assertThat(pageExists(ShiftNotificationLinks.swaps(null))).isTrue();
        assertThat(pageExists(ShiftNotificationLinks.changeRequests("sakura-fc", 5L)
                .replace("sakura-fc", "{slug}").replace("/5/", "/{scheduleId}/"))).isTrue();
    }

    @Test
    @DisplayName("旧: /shifts/schedules/x と /shifts/swap-requests/x は FE に実在しない（遷移先にしてはならない）")
    void 旧パスは実在しない() {
        assertThat(pageExists("/shifts/schedules/x")).isFalse();
        assertThat(pageExists("/shifts/swap-requests/x")).isFalse();
    }

    @Test
    @DisplayName("全員向けの遷移先は自分のシフト（/my/shift）")
    void 自分のシフト() {
        assertThat(ShiftNotificationLinks.myShift()).isEqualTo("/my/shift");
    }

    @Test
    @DisplayName("交代申請は slug を埋めて ?tab=swaps、slug が無ければ通知一覧へ退避する")
    void 交代申請の遷移先() {
        assertThat(ShiftNotificationLinks.swaps("sakura-fc")).isEqualTo("/teams/sakura-fc/shifts?tab=swaps");
        assertThat(ShiftNotificationLinks.swaps(null)).isEqualTo("/notifications");
        assertThat(ShiftNotificationLinks.swaps(" ")).isEqualTo("/notifications");
    }

    @Test
    @DisplayName("変更依頼は slug とスケジュールを埋め、slug が無ければ通知一覧へ退避する")
    void 変更依頼の遷移先() {
        assertThat(ShiftNotificationLinks.changeRequests("sakura-fc", 5L))
                .isEqualTo("/teams/sakura-fc/shifts/5/change-requests");
        assertThat(ShiftNotificationLinks.changeRequests(null, 5L)).isEqualTo("/notifications");
    }
}
