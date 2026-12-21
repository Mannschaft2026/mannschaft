package com.mannschaft.app.facility.service;

import com.mannschaft.app.facility.entity.HolidayMasterEntity;
import com.mannschaft.app.facility.repository.HolidayMasterRepository;
import com.mannschaft.app.facility.dto.HolidayDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link HolidayQueryService} の単体テスト。
 * 祝日判定・祝日一覧取得を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("HolidayQueryService 単体テスト")
class HolidayQueryServiceTest {

    @Mock
    private HolidayMasterRepository holidayMasterRepository;

    @InjectMocks
    private HolidayQueryService holidayService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final LocalDate NEW_YEAR = LocalDate.of(2026, 1, 1);
    private static final LocalDate NORMAL_DAY = LocalDate.of(2026, 3, 25);
    private static final Long SCOPE_ID = 10L;

    private HolidayMasterEntity createHoliday(LocalDate date, String name) {
        return HolidayMasterEntity.builder()
                .id(1L)
                .scopeType("SYSTEM")
                .scopeId(0L)
                .holidayDate(date)
                .name(name)
                .country("JP")
                .isRecurring(false)
                .build();
    }

    // ========================================
    // isSystemHoliday
    // ========================================

    @Nested
    @DisplayName("isSystemHoliday")
    class IsSystemHoliday {

        @Test
        @DisplayName("正常系: システム祝日の場合trueを返す")
        void isSystemHoliday_祝日_true() {
            // Given
            given(holidayMasterRepository.existsByScopeTypeAndScopeIdAndHolidayDate(
                    "SYSTEM", 0L, NEW_YEAR)).willReturn(true);

            // When
            boolean result = holidayService.isSystemHoliday(NEW_YEAR);

            // Then
            assertThat(result).isTrue();
            verify(holidayMasterRepository).existsByScopeTypeAndScopeIdAndHolidayDate("SYSTEM", 0L, NEW_YEAR);
        }

        @Test
        @DisplayName("正常系: 平日の場合falseを返す")
        void isSystemHoliday_平日_false() {
            // Given
            given(holidayMasterRepository.existsByScopeTypeAndScopeIdAndHolidayDate(
                    "SYSTEM", 0L, NORMAL_DAY)).willReturn(false);

            // When
            boolean result = holidayService.isSystemHoliday(NORMAL_DAY);

            // Then
            assertThat(result).isFalse();
        }
    }

    // ========================================
    // isHoliday
    // ========================================

    @Nested
    @DisplayName("isHoliday")
    class IsHoliday {

        @Test
        @DisplayName("正常系: スコープ固有の祝日の場合trueを返す")
        void isHoliday_スコープ祝日_true() {
            // Given
            given(holidayMasterRepository.isHoliday(NEW_YEAR, "TEAM", SCOPE_ID)).willReturn(true);

            // When
            boolean result = holidayService.isHoliday(NEW_YEAR, "TEAM", SCOPE_ID);

            // Then
            assertThat(result).isTrue();
        }

        @Test
        @DisplayName("正常系: 祝日でない場合falseを返す")
        void isHoliday_祝日でない_false() {
            // Given
            given(holidayMasterRepository.isHoliday(NORMAL_DAY, "TEAM", SCOPE_ID)).willReturn(false);

            // When
            boolean result = holidayService.isHoliday(NORMAL_DAY, "TEAM", SCOPE_ID);

            // Then
            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("正常系: ORGANIZATIONスコープで祝日判定")
        void isHoliday_ORGANIZATIONスコープ_正常判定() {
            // Given
            given(holidayMasterRepository.isHoliday(NEW_YEAR, "ORGANIZATION", SCOPE_ID)).willReturn(true);

            // When
            boolean result = holidayService.isHoliday(NEW_YEAR, "ORGANIZATION", SCOPE_ID);

            // Then
            assertThat(result).isTrue();
        }
    }

    // ========================================
    // getHolidaysInRange
    // ========================================

    @Nested
    @DisplayName("getHolidaysInRange")
    class GetHolidaysInRange {

        @Test
        @DisplayName("正常系: 期間内の祝日一覧が返る")
        void getHolidaysInRange_期間内祝日_一覧が返る() {
            // Given
            LocalDate from = LocalDate.of(2026, 1, 1);
            LocalDate to = LocalDate.of(2026, 1, 31);
            HolidayMasterEntity holiday1 = createHoliday(LocalDate.of(2026, 1, 1), "元日");
            HolidayMasterEntity holiday2 = createHoliday(LocalDate.of(2026, 1, 13), "成人の日");
            given(holidayMasterRepository.findHolidaysInRange(from, to, "TEAM", SCOPE_ID))
                    .willReturn(List.of(holiday1, holiday2));

            // When
            List<HolidayDto> result = holidayService.getHolidaysInRange(from, to, "TEAM", SCOPE_ID);

            // Then
            assertThat(result).extracting(HolidayDto::holidayDate, HolidayDto::name)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(holiday1.getHolidayDate(), "元日"),
                            org.assertj.core.groups.Tuple.tuple(holiday2.getHolidayDate(), "成人の日"));
            verify(holidayMasterRepository).findHolidaysInRange(from, to, "TEAM", SCOPE_ID);
        }

        @Test
        @DisplayName("境界値: 期間内に祝日がない場合は空リスト")
        void getHolidaysInRange_祝日なし_空リスト() {
            // Given
            LocalDate from = LocalDate.of(2026, 6, 1);
            LocalDate to = LocalDate.of(2026, 6, 30);
            given(holidayMasterRepository.findHolidaysInRange(from, to, "TEAM", SCOPE_ID))
                    .willReturn(List.of());

            // When
            List<HolidayDto> result = holidayService.getHolidaysInRange(from, to, "TEAM", SCOPE_ID);

            // Then
            assertThat(result).isEmpty();
        }
    }

}
