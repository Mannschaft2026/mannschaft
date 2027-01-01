package com.mannschaft.app.schedule.dto;

import java.time.LocalDateTime;

/**
 * 未ログインの閲覧者へ出してよい予定の日時。題名・場所・説明は持たせない（呼び出し側から漏れないようにするため）。
 *
 * @param startAt 開始日時（サーバー保持形式の壁時計）
 * @param endAt   終了日時。未設定なら null
 * @param allDay  終日の予定か
 */
public record SchedulePublicPeriod(LocalDateTime startAt, LocalDateTime endAt, boolean allDay) {
}
