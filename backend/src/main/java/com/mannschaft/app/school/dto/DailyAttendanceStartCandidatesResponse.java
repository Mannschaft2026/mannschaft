package com.mannschaft.app.school.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/** 朝の点呼をまだ記録していない日にも表示する開始候補のページ。 */
@Getter
@Builder
public class DailyAttendanceStartCandidatesResponse {

    private List<DailyStartCandidate> items;
    private long total;
    private int page;
    private int size;

    /** 候補者と、存在すれば対象日の保存済み日次記録。 */
    @Getter
    @Builder
    @Schema(name = "DailyStartCandidate")
    public static class DailyStartCandidate {
        private Long studentUserId;
        private String displayName;
        @Schema(description = "対象日の保存済み日次記録。未記録なら null", nullable = true)
        private DailyAttendanceResponse record;
    }
}
