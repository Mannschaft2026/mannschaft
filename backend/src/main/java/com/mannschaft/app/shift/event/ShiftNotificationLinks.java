package com.mannschaft.app.shift.event;

/**
 * シフト系の通知が指す FE の遷移先（{@code actionUrl}）の<b>唯一の定義</b>（CMP-261203-1210）。
 *
 * <p>通知の遷移先が FE に実在しないページ（404）を指す事故（{@code /shifts/schedules/{id}} と
 * {@code /shifts/swap-requests/{id}} は FE に無い）を防ぐため、遷移先はここの定数・メソッドだけを使い、
 * 単体テスト {@code ShiftNotificationLinksTest} が FE の {@code frontend/app/pages} に実在することを検査する。
 * {@code {slug}} はチームの URL 識別子、{@code {scheduleId}} はスケジュール ID の置換位置。</p>
 */
public final class ShiftNotificationLinks {

    /**
     * 全員向けの遷移先: 自分のシフト（FE: {@code pages/my/shift.vue}）。
     * チーム全員（担当でない人・SUPPORTER を含む）に届く通知の遷移先に使える。
     * {@code /shift/{id}} は SUPPORTER だと 403 になるため全員向けには使わない。
     * FE のチーム絞り込みは画面内の状態でクエリでは指定できないため、パラメータは付けない。
     */
    public static final String MY_SHIFT = "/my/shift";

    /** チームのシフト画面の交代申請タブ（FE: {@code pages/teams/[slug]/shifts.vue} の {@code ?tab=swaps}）。 */
    public static final String TEAM_SWAPS = "/teams/{slug}/shifts?tab=swaps";

    /** チームの変更依頼画面（FE: {@code pages/teams/[slug]/shifts/[scheduleId]/change-requests.vue}）。 */
    public static final String TEAM_CHANGE_REQUESTS = "/teams/{slug}/shifts/{scheduleId}/change-requests";

    /** slug が解決できないとき（削除済みなど）の遷移先: 通知一覧（FE: {@code pages/notifications}）。 */
    public static final String NOTIFICATIONS = "/notifications";

    private ShiftNotificationLinks() {
    }

    /** 自分のシフト。公開通知のほか、割当の追加・解除の通知からも再利用する。 */
    public static String myShift() {
        return MY_SHIFT;
    }

    /** チームの交代申請タブ。slug が解決できなければ通知一覧。 */
    public static String swaps(String slug) {
        if (isBlank(slug)) {
            return NOTIFICATIONS;
        }
        return TEAM_SWAPS.replace("{slug}", slug);
    }

    /** チームの変更依頼画面。slug が解決できなければ通知一覧。 */
    public static String changeRequests(String slug, Long scheduleId) {
        if (isBlank(slug) || scheduleId == null) {
            return NOTIFICATIONS;
        }
        return TEAM_CHANGE_REQUESTS.replace("{slug}", slug).replace("{scheduleId}", String.valueOf(scheduleId));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
