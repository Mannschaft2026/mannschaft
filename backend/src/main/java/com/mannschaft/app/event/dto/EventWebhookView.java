package com.mannschaft.app.event.dto;

/**
 * イベントを外部（送信 Webhook）へ知らせるときに使ってよい情報。scalar だけを運び、Entity を外へ出さない。
 *
 * @param eventId        イベント（events）の ID
 * @param teamId         チームのイベントならチーム ID、そうでなければ null
 * @param organizationId 組織のイベントなら組織 ID、そうでなければ null
 * @param scheduleId     紐づく予定の ID。無ければ null
 * @param visibility     公開範囲（{@code EventVisibility} の名前）
 * @param deliverable    いまの状態で外部へ送ってよいか（紐づく予定の制限も含めて判定済み）
 * @param title          題名（subtitle、無ければ slug）。送ってはいけないイベント（{@code deliverable=false}）では null
 */
public record EventWebhookView(Long eventId, Long teamId, Long organizationId, Long scheduleId, String visibility,
                               boolean deliverable, String title) {
}
