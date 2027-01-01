package com.mannschaft.app.admin.event;

import com.mannschaft.app.admin.MaintenanceMode;

import java.time.Instant;

/**
 * メンテナンス予定が登録された（F10.1）。コミット後に監査ログへ記録するために発行する。
 *
 * @param scheduleId  登録された予定
 * @param mode        予定のモード
 * @param startsAt    開始日時
 * @param endsAt      終了日時
 * @param actorUserId 登録した運営者
 */
public record MaintenanceScheduledEvent(Long scheduleId, MaintenanceMode mode, Instant startsAt, Instant endsAt,
                                        Long actorUserId) {
}
