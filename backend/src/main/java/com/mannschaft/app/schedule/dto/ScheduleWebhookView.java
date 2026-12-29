package com.mannschaft.app.schedule.dto;

/**
 * 予定を外部（送信 Webhook）へ知らせるときに使ってよい情報。scalar だけを運び、Entity を外へ出さない。
 *
 * @param scheduleId     予定 ID
 * @param teamId         チームの予定ならチーム ID、そうでなければ null
 * @param organizationId 組織の予定なら組織 ID、そうでなければ null
 * @param deliverable    いまの状態で外部へ送ってよいか
 * @param title          題名。送ってはいけない予定（{@code deliverable=false}）では null
 */
public record ScheduleWebhookView(Long scheduleId, Long teamId, Long organizationId, boolean deliverable,
                                  String title) {
}
