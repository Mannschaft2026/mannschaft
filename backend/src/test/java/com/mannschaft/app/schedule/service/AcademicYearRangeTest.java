package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.schedule.ScheduleEventCategoryErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.DateTimeException;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 年度範囲の共通処理の時刻境界・例外契約を固定する。
 */
class AcademicYearRangeTest {

    @Test
    void null日時_既存と同じNullPointerExceptionを返す() {
        assertThatNullPointerException().isThrownBy(() -> AcademicYearRange.validate(null, 2025));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-04-01T00:00:00", "2026-03-31T23:59:59.999999999", "2025-06-15T10:00:00"})
    void 年度内の日時_共通処理で許容する(LocalDateTime startAt) {
        assertThatCode(() -> AcademicYearRange.validate(startAt, 2025)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025-03-31T23:59:59.999999999", "2026-04-01T00:00:00"})
    void 年度外の日時_共通処理で同じ例外コードを返す(LocalDateTime startAt) {
        assertThatThrownBy(() -> AcademicYearRange.validate(startAt, 2025))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ScheduleEventCategoryErrorCode.ACADEMIC_YEAR_DATE_MISMATCH);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, Integer.MAX_VALUE, 999999999})
    void 範囲外年度_null日時より先に既存の日時例外を返す(int academicYear) {
        assertThatThrownBy(() -> AcademicYearRange.validate(null, academicYear))
                .isInstanceOf(DateTimeException.class);
    }

}
