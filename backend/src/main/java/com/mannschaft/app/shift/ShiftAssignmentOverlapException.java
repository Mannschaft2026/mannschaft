package com.mannschaft.app.shift;

import com.mannschaft.app.common.BusinessException;
import lombok.Getter;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * 同じシフト表内で、同一メンバーの割当が時間的に重なるため割当を拒否する例外（CMP-261125-2115・409 SHIFT_042）。
 *
 * <p>重なる相手の枠を {@code error.details.conflicts} で返す
 * （{@link ShiftAssignmentOverlapErrorResponse}。{@code GlobalExceptionHandler} が組み立てる）。
 * 別のシフト表・別チームの枠は含めない（マスター裁定 R1）。</p>
 */
@Getter
public class ShiftAssignmentOverlapException extends BusinessException {

    /** 重なる相手の枠。{@code LocalDateTime} 型の項目は持たない（DateTimeAndZoneGuardTest）。 */
    @io.swagger.v3.oas.annotations.media.Schema(name = "ShiftAssignmentOverlapConflict",
            description = "重なる相手の枠（同じシフト表の枠）。userId は重なっているメンバー")
    public record Conflict(Long userId, Long slotId, LocalDate slotDate,
                           LocalTime startTime, LocalTime endTime, boolean endsNextDay) {
    }

    private final transient List<Conflict> conflicts;

    public ShiftAssignmentOverlapException(List<Conflict> conflicts) {
        super(ShiftErrorCode.DUPLICATE_ASSIGNMENT);
        this.conflicts = List.copyOf(conflicts);
    }
}
