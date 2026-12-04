package com.mannschaft.app.school.dto;

import com.mannschaft.app.schedule.AttendanceStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/** 時限点呼をまだ記録していない日にも表示する開始候補のページ。 */
@Getter
@Builder
public class PeriodAttendanceStartCandidatesResponse {

    private List<PeriodStartCandidate> items;
    private long total;
    private int page;
    private int size;

    /** 候補者と、日次・直前時限・当該時限の保存済み状態。 */
    @Getter
    @Builder
    @Schema(name = "PeriodStartCandidate")
    public static class PeriodStartCandidate {
        private Long studentUserId;
        private String displayName;
        @Schema(description = "対象時限の保存済み記録。未記録なら null", nullable = true)
        private PeriodAttendanceResponse record;
        @Schema(description = "対象日の日次状態。未記録なら null", nullable = true)
        private AttendanceStatus dailyStatus;
        @Schema(description = "直前時限の状態。第1時限または未記録なら null", nullable = true)
        private AttendanceStatus previousPeriodStatus;
    }
}
