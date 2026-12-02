package com.mannschaft.app.common.util;

import com.mannschaft.app.auth.AgeGroup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AgeGroupCalculator} の単体テスト。
 * 日本の学年制度（4月2日 cutoff）に基づくグループ計算と未成年判定を検証する。
 */
@DisplayName("AgeGroupCalculator 単体テスト")
class AgeGroupCalculatorTest {

    // ========================================
    // calculate（AgeGroup計算）
    // ========================================

    @Nested
    @DisplayName("calculate - AgeGroup 計算")
    class Calculate {

        @Test
        @DisplayName("N-01: 4月1日生まれは当年度扱い（小1境界: 2019-04-01, base: 2026-04-15 → ELEMENTARY_LOWER）")
        void n01_april1_birthday_elementary_lower() {
            LocalDate birthDate = LocalDate.of(2019, 4, 1);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.ELEMENTARY_LOWER);
        }

        @Test
        @DisplayName("N-02: 4月2日生まれは翌年度扱い（2019-04-02, base: 2026-04-15 → ELEMENTARY_LOWER）")
        void n02_april2_birthday_elementary_lower() {
            // 2019-04-02 生まれ: 学年基準日(2026-04-01)時点では6歳 → ELEMENTARY_LOWER
            LocalDate birthDate = LocalDate.of(2019, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.ELEMENTARY_LOWER);
        }

        @Test
        @DisplayName("N-03: 3月31日生まれは前の年度扱い（2018-03-31, base: 2026-04-15 → ELEMENTARY_MIDDLE）")
        void n03_march31_birthday_elementary_middle() {
            // 2018-03-31 生まれ: 学年基準日(2026-04-01)時点では8歳 → ELEMENTARY_MIDDLE
            LocalDate birthDate = LocalDate.of(2018, 3, 31);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.ELEMENTARY_MIDDLE);
        }

        @Test
        @DisplayName("N-04: 成人判定（1998-04-02, base: 2026-04-15 → ADULT）")
        void n04_adult() {
            // 1998-04-02 生まれ: 学年基準日(2026-04-01)時点では27歳 → ADULT
            LocalDate birthDate = LocalDate.of(1998, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.ADULT);
        }

        @Test
        @DisplayName("N-07: 1月1日生まれの年度内計算（2010-01-01, base: 2026-06-01 → SENIOR_HIGH）")
        void n07_january_birthday_senior_high() {
            // base: 2026-06-01 → monthValue(6) >= 4 → fiscalStart = 2026-04-01
            // ChronoUnit.YEARS.between(2010-01-01, 2026-04-01) = 16年 → SENIOR_HIGH
            // ※ 1月1日生まれは4月2日以降のため、同学年の4月生まれより1つ上の学年扱いに注意
            LocalDate birthDate = LocalDate.of(2010, 1, 1);
            LocalDate baseDate = LocalDate.of(2026, 6, 1);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.SENIOR_HIGH);
        }

        @Test
        @DisplayName("N-08: 年度またぎのbaseDate（base: 2026-01-15 → 年度は2025年度扱い）")
        void n08_base_date_before_april() {
            // base: 2026-01-15 → 1月なので年度は2025年度 → fiscalStart = 2025-04-01
            // 2006-04-02 生まれ: between(2006-04-02, 2025-04-01) = 18年 → ADULT
            LocalDate birthDate = LocalDate.of(2006, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 1, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            // fiscalStart = 2025-04-01, between(2006-04-02, 2025-04-01) = 18 → ADULT
            assertThat(result).isEqualTo(AgeGroup.ADULT);
        }

        @Test
        @DisplayName("JUNIOR_HIGH: 中学生（12〜14歳）")
        void junior_high() {
            // 2014-04-02 生まれ: 学年基準日(2026-04-01)時点では11年 → ELEMENTARY_UPPER
            // 2013-04-02 生まれ: between = 12 → JUNIOR_HIGH
            LocalDate birthDate = LocalDate.of(2013, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.JUNIOR_HIGH);
        }

        @Test
        @DisplayName("SENIOR_HIGH: 高校生（15〜17歳）")
        void senior_high() {
            // 2010-04-02 生まれ: between(2010-04-02, 2026-04-01) = 15 → SENIOR_HIGH
            LocalDate birthDate = LocalDate.of(2010, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.SENIOR_HIGH);
        }

        @Test
        @DisplayName("ELEMENTARY_UPPER: 小学校高学年（10〜11歳）")
        void elementary_upper() {
            // 2015-04-02 生まれ: between(2015-04-02, 2026-04-01) = 10 → ELEMENTARY_UPPER
            LocalDate birthDate = LocalDate.of(2015, 4, 2);
            LocalDate baseDate = LocalDate.of(2026, 4, 15);

            AgeGroup result = AgeGroupCalculator.calculate(birthDate, baseDate);

            assertThat(result).isEqualTo(AgeGroup.ELEMENTARY_UPPER);
        }
    }

    // ========================================
    // isMinor（未成年判定）
    // ========================================

    @Nested
    @DisplayName("isMinor - 未成年判定（実年齢）")
    class IsMinor {

        @Test
        @DisplayName("N-05: isMinor 境界値 - 17歳364日 → true")
        void n05_17years_364days_is_minor() {
            // 2008-05-20 生まれ: base: 2026-05-19 → 17歳364日 → true
            LocalDate birthDate = LocalDate.of(2008, 5, 20);
            LocalDate baseDate = LocalDate.of(2026, 5, 19);

            boolean result = AgeGroupCalculator.isMinor(birthDate, baseDate);

            assertThat(result).isTrue();
        }

        @Test
        @DisplayName("N-06: isMinor 境界値 - 18歳ちょうど → false")
        void n06_exactly_18_is_not_minor() {
            // 2008-05-19 生まれ: base: 2026-05-19 → 18歳ちょうど → false
            LocalDate birthDate = LocalDate.of(2008, 5, 19);
            LocalDate baseDate = LocalDate.of(2026, 5, 19);

            boolean result = AgeGroupCalculator.isMinor(birthDate, baseDate);

            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("18歳1日後 → false（成人）")
        void day_after_18th_birthday_is_not_minor() {
            LocalDate birthDate = LocalDate.of(2008, 5, 18);
            LocalDate baseDate = LocalDate.of(2026, 5, 19);

            boolean result = AgeGroupCalculator.isMinor(birthDate, baseDate);

            assertThat(result).isFalse();
        }

        @Test
        @DisplayName("17歳11ヶ月 → true（未成年）")
        void seventeen_years_eleven_months_is_minor() {
            LocalDate birthDate = LocalDate.of(2008, 6, 19);
            LocalDate baseDate = LocalDate.of(2026, 5, 19);

            boolean result = AgeGroupCalculator.isMinor(birthDate, baseDate);

            assertThat(result).isTrue();
        }
    }

    // ========================================
    // isMinorAt（時刻と基準タイムゾーンで判定。CMP-261122-2356）
    // ========================================

    @Nested
    @DisplayName("isMinorAt - 指定ゾーンの暦日での未成年判定（JST の例）")
    class IsMinorAt {

        private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
        /** 誕生日 2008-06-15 の利用者が 18 歳になる日は 2026-06-15（JST）。 */
        private final LocalDate birthDate = LocalDate.of(2008, 6, 15);

        @Test
        @DisplayName("誕生日の前日（JST 6/14 23:59 = UTC 6/14 14:59）は未成年")
        void 誕生日前日は未成年() {
            assertThat(AgeGroupCalculator.isMinorAt(birthDate, Instant.parse("2026-06-14T14:59:59Z"), JST)).isTrue();
        }

        @Test
        @DisplayName("誕生日当日 JST 0:00（= UTC 前日 15:00）から成人（旧実装は UTC 日付で未成年と誤判定していた）")
        void 誕生日当日のJST0時は成人() {
            assertThat(AgeGroupCalculator.isMinorAt(birthDate, Instant.parse("2026-06-14T15:00:00Z"), JST)).isFalse();
        }

        @Test
        @DisplayName("誕生日当日 JST 9:00 直前（UTC 6/14 23:59、UTC 日付では前日）も成人")
        void 誕生日当日のJST午前は成人() {
            assertThat(AgeGroupCalculator.isMinorAt(birthDate, Instant.parse("2026-06-14T23:59:59Z"), JST)).isFalse();
        }

        @Test
        @DisplayName("誕生日の翌日は成人")
        void 誕生日翌日は成人() {
            assertThat(AgeGroupCalculator.isMinorAt(birthDate, Instant.parse("2026-06-15T15:00:00Z"), JST)).isFalse();
        }

        @Test
        @DisplayName("基準タイムゾーンを UTC にすると同じ瞬間でも判定が変わる（ゾーンが効いている）")
        void UTCでは前日扱い() {
            assertThat(AgeGroupCalculator.isMinorAt(birthDate, Instant.parse("2026-06-14T15:00:00Z"), ZoneId.of("UTC")))
                    .isTrue();
        }
    }

    // ========================================
    // isMinorInUserZone（利用者の users.timezone で「今日」を決める。CMP-261122-2356 マスター裁可）
    // ========================================

    @Nested
    @DisplayName("isMinorInUserZone - 利用者 TZ の暦日で年齢が上がる")
    class IsMinorInUserZone {

        /** 18 歳の誕生日は 2026-06-15（各利用者の TZ の暦日）。 */
        private final LocalDate birthDate = LocalDate.of(2008, 6, 15);

        @Test
        @DisplayName("Pacific/Kiritimati（UTC+14）: UTC 6/14 10:00 は現地 6/15 0:00 → 成人（UTC では前日）")
        void キリティマティは現地の誕生日0時で成人() {
            Instant atLocalMidnight = Instant.parse("2026-06-14T10:00:00Z");
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight, "Pacific/Kiritimati")).isFalse();
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight.minusSeconds(1), "Pacific/Kiritimati"))
                    .isTrue();
            // 同じ瞬間でも JST（6/14 19:00）の利用者はまだ未成年
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight, "Asia/Tokyo")).isTrue();
        }

        @Test
        @DisplayName("Pacific/Pago_Pago（UTC-11）: UTC 6/15 10:59 は現地 6/14 23:59 → 未成年、UTC 6/15 11:00 で成人")
        void パゴパゴは現地の誕生日0時まで未成年() {
            Instant atLocalMidnight = Instant.parse("2026-06-15T11:00:00Z");
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight.minusSeconds(1), "Pacific/Pago_Pago"))
                    .isTrue();
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight, "Pacific/Pago_Pago")).isFalse();
            // 同じ「UTC では誕生日」の瞬間でも JST（6/15 19:59）の利用者は成人
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, atLocalMidnight.minusSeconds(1), "Asia/Tokyo"))
                    .isFalse();
        }

        @Test
        @DisplayName("timezone 未設定（null・空白）は Asia/Tokyo とみなす")
        void 未設定はJST() {
            Instant jstMidnight = Instant.parse("2026-06-14T15:00:00Z");
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, jstMidnight, null)).isFalse();
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, jstMidnight.minusSeconds(1), null)).isTrue();
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, jstMidnight, " ")).isFalse();
        }

        @Test
        @DisplayName("timezone が不正な文字列なら Asia/Tokyo とみなす（例外にしない）")
        void 不正値はJST() {
            Instant jstMidnight = Instant.parse("2026-06-14T15:00:00Z");
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, jstMidnight, "Mars/Olympus")).isFalse();
            assertThat(AgeGroupCalculator.isMinorInUserZone(birthDate, jstMidnight.minusSeconds(1), "Mars/Olympus")).isTrue();
        }

        @Test
        @DisplayName("2/29 生まれ: 平年の 18 歳は利用者 TZ の 2/28 0:00 で成人（Kiritimati で UTC 2/27 10:00）")
        void うるう日生まれは平年2月28日で成人() {
            LocalDate leapBirth = LocalDate.of(2008, 2, 29);
            Instant kiritimatiFeb28 = Instant.parse("2026-02-27T10:00:00Z");
            assertThat(AgeGroupCalculator.isMinorInUserZone(leapBirth, kiritimatiFeb28.minusSeconds(1), "Pacific/Kiritimati"))
                    .isTrue();
            assertThat(AgeGroupCalculator.isMinorInUserZone(leapBirth, kiritimatiFeb28, "Pacific/Kiritimati")).isFalse();
            // Pago_Pago では同じ瞬間は 2/27 → 未成年
            assertThat(AgeGroupCalculator.isMinorInUserZone(leapBirth, kiritimatiFeb28, "Pacific/Pago_Pago")).isTrue();
        }
    }
}
