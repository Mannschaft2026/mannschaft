package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.schedule.ScheduleEventCategoryErrorCode;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 予定の開始日時が4月始まりの指定年度に含まれるか検証する。
 * 保持形式へ変換済みの日時を日付で比較し、年度末日の全時刻を許容する。
 */
final class AcademicYearRange {

    private AcademicYearRange() {
    }

    /** 年度の日付生成を入力日時の参照より先に行い、既存の例外順を維持する。 */
    static void validate(LocalDateTime startAt, int academicYear) {
        LocalDate yearStart = LocalDate.of(academicYear, 4, 1);
        LocalDate yearEnd = LocalDate.of(academicYear + 1, 3, 31);
        LocalDate startDate = startAt.toLocalDate();

        if (startDate.isBefore(yearStart) || startDate.isAfter(yearEnd)) {
            throw new BusinessException(ScheduleEventCategoryErrorCode.ACADEMIC_YEAR_DATE_MISMATCH);
        }
    }
}
