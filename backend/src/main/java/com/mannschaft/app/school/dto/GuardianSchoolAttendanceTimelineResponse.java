package com.mannschaft.app.school.dto;

import com.mannschaft.app.schedule.AttendanceStatus;

import java.time.LocalDate;
import java.util.List;

/** 保護者向けの出欠タイムラインと、現在連絡を送れる学校・学級。 */
public record GuardianSchoolAttendanceTimelineResponse(
        Long studentUserId,
        LocalDate attendanceDate,
        List<GuardianSchoolAttendanceClass> classes,
        List<GuardianSchoolAttendancePeriod> periods) {

    /** 学校・学級を選ぶための最小情報。 */
    public record GuardianSchoolAttendanceClass(Long teamId, String teamName) { }

    /** 本人向け・教員向け応答とは別に、保護者の表示に必要な項目だけを返す。 */
    public record GuardianSchoolAttendancePeriod(
            Long teamId, Integer periodNumber, AttendanceStatus status, String subjectName, Integer lateMinutes) { }
}
