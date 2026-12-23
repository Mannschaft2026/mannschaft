package com.mannschaft.app.shift.api;

import com.mannschaft.app.shift.service.ShiftPublicationReservationService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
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

    /** 予約が保護する、予算計上に必要な勤務枠の入力。 */
    public record ReservedSlotInput(long slotId, LocalDate slotDate, LocalTime startTime, LocalTime endTime,
                                    boolean endsNextDay, List<Long> assignedUserIds) {
        public ReservedSlotInput {
            assignedUserIds = List.copyOf(assignedUserIds);
        }
    }

    /**
     * 有効な同一試行が保護している勤務枠の現在値を、自領TXから返す。
     *
     * @return 枠が親に存在しないか論理削除済みの場合は空
     * @throws IllegalStateException 対象の公開世代に一致する有効予約がない場合
     */
    public Optional<ReservedSlotInput> readReservedSlot(Long scheduleId, long generation, UUID attemptId, long slotId) {
        return reservations.readReservedSlot(scheduleId, generation, attemptId, slotId);
    }

    /**
     * 有効な同一試行が保護している勤務枠を、勤務日・開始時刻・枠IDの順に自領TXから返す。
     *
     * @return 未削除の枠がない場合は空の一覧
     * @throws IllegalStateException 対象の公開世代に一致する有効予約がない場合
     */
    public List<ReservedSlotInput> readReservedSlots(Long scheduleId, long generation, UUID attemptId) {
        return reservations.readReservedSlots(scheduleId, generation, attemptId);
    }

    /** 呼び出し側が自領で永続化した終端状態を渡す。 */
    public ReservationState close(Long scheduleId, long generation, UUID attemptId, Outcome outcome) {
        return reservations.close(scheduleId, generation, attemptId, outcome);
    }
}
