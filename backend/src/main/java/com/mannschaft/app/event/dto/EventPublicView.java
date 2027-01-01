package com.mannschaft.app.event.dto;

import java.time.OffsetDateTime;

/**
 * 公開ページの一覧に使うイベントの情報（F19.1）。scalar だけを運び、Entity を外へ出さない。
 *
 * @param eventId           イベント ID
 * @param slug              スラグ
 * @param title             表示する題名（サブタイトルが空白ならスラグ）
 * @param subtitle          サブタイトル
 * @param summary           概要（全文）
 * @param status            ステータス名
 * @param venueName         会場名
 * @param venueAddress      会場住所
 * @param maxCapacity       最大定員。無制限なら null
 * @param registrationCount 参加登録数
 * @param scheduleId        紐付く予定の ID。無ければ null。日時の照会にだけ使い、応答には載せない
 * @param createdAt         作成日時
 */
public record EventPublicView(Long eventId, String slug, String title, String subtitle, String summary, String status,
                              String venueName, String venueAddress, Integer maxCapacity, Integer registrationCount,
                              Long scheduleId, OffsetDateTime createdAt) {
}
