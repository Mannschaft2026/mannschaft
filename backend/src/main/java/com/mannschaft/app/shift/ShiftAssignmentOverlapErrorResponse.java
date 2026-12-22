package com.mannschaft.app.shift;

import com.mannschaft.app.common.ErrorResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 割当の重なり 409（{@code SHIFT_042}）の応答。重なる相手の枠を {@code error.details.conflicts} で返す
 * （CMP-261125-2115）。金型は {@link ShiftHourlyRateMissingErrorResponse}。
 *
 * <p>{@code conflicts} は slotId 昇順・(userId, slotId) の重複なし。時刻は {@code slotDate}（日付）と
 * {@code startTime}/{@code endTime}（時刻）に分けて返し、{@code LocalDateTime} 型の項目は持たない。</p>
 */
@Getter
@Schema(name = "ShiftAssignmentOverlapErrorResponse", description = "同じシフト表内で時間が重なる割当の 409 応答（SHIFT_042）")
public class ShiftAssignmentOverlapErrorResponse {

    private final ErrorDetail error;

    public ShiftAssignmentOverlapErrorResponse(String code, String message,
                                               List<ShiftAssignmentOverlapException.Conflict> conflicts) {
        this.error = new ErrorDetail(code, message, List.of(), new Details(conflicts));
    }

    @Getter
    @RequiredArgsConstructor
    @Schema(name = "ShiftAssignmentOverlapErrorDetail")
    public static class ErrorDetail {
        private final String code;
        private final String message;
        private final List<ErrorResponse.FieldError> fieldErrors;
        private final Details details;
    }

    @Getter
    @RequiredArgsConstructor
    @Schema(name = "ShiftAssignmentOverlapErrorDetails")
    public static class Details {
        @Schema(description = "重なる相手の枠（同じシフト表の枠だけ。slotId 昇順）")
        private final List<ShiftAssignmentOverlapException.Conflict> conflicts;
    }
}
