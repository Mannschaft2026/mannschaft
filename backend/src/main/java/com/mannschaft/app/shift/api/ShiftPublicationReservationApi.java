package com.mannschaft.app.shift.api;

import com.mannschaft.app.shift.service.ShiftPublicationReservationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** 公開状態の確認と予算処理の間に、シフト側で予約を保持する。 */
@Component
@RequiredArgsConstructor
public class ShiftPublicationReservationApi {
    private final ShiftPublicationReservationService reservations;

    public enum ReservationState { ACTIVE, COMMITTED, ABORTED, UNAVAILABLE, BUSY }
    public enum Outcome { COMMITTED, ABORTED }

    public ReservationState reserve(Long scheduleId, long generation, UUID attemptId) {
        return reservations.reserve(scheduleId, generation, attemptId);
    }

    /** 呼び出し側が自領で永続化した終端状態を渡す。 */
    public ReservationState close(Long scheduleId, long generation, UUID attemptId, Outcome outcome) {
        return reservations.close(scheduleId, generation, attemptId, outcome);
    }
}
