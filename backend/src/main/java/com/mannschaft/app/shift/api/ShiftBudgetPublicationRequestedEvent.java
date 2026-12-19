package com.mannschaft.app.shift.api;

import com.mannschaft.app.common.event.ReliableEvent;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * シフト公開を予算側へ渡す確実配信イベント。
 * {@code executionId} は公開側が発行時に固定し、再配信でも変えない。
 * {@code publicationGenerationId} は同じシフト親の中で特定の公開世代を識別する順序付きのキー。
 * 実行者がいなければ {@code triggeredByUserId} は null。金額・枠の利用者情報・組織はpayloadへ載せない。
 */
public record ShiftBudgetPublicationRequestedEvent(
        UUID executionId,
        Long scheduleId,
        Long teamId,
        long publicationGenerationId,
        Long triggeredByUserId,
        LocalDateTime occurredAt) implements ReliableEvent {

    public ShiftBudgetPublicationRequestedEvent {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(teamId, "teamId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (scheduleId <= 0 || teamId <= 0 || publicationGenerationId < 0) {
            throw new IllegalArgumentException("公開予約依頼の識別子または公開世代が不正です");
        }
    }
}
