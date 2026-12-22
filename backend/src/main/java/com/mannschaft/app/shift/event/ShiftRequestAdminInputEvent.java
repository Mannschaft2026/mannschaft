package com.mannschaft.app.shift.event;

import java.time.LocalDate;

/**
 * シフト管理者がメンバーのシフト希望を入力・変更・削除したことを本人へ知らせるイベント（CMP-261204-2259）。
 *
 * <p>業務トランザクションの中で publish し、{@link ShiftRequestAdminInputNotificationListener} が
 * {@code AFTER_COMMIT} で本人へ通知する（ロールバックした操作は通知しない）。</p>
 *
 * @param requestId    希望 ID
 * @param scheduleId   シフト表 ID
 * @param teamId       シフト表のチーム ID（スケジュール実体由来）
 * @param targetUserId 希望の持ち主（通知の宛先）
 * @param actorUserId  操作したシフト管理者
 * @param action       操作の種類
 * @param slotDate     希望日
 */
public record ShiftRequestAdminInputEvent(
        Long requestId,
        Long scheduleId,
        Long teamId,
        Long targetUserId,
        Long actorUserId,
        Action action,
        LocalDate slotDate) {

    /** 管理者の操作の種類。 */
    public enum Action {
        /** 新規入力。 */
        CREATED,
        /** 変更。 */
        UPDATED,
        /** 削除。 */
        DELETED
    }
}
