package com.mannschaft.app.family.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AnniversaryOccurrenceCalculator 単体テスト（次に来る日）")
class AnniversaryOccurrenceCalculatorTest {

    @ParameterizedTest(name = "{0}（毎年={1}）を {2} から見ると {3}")
    @DisplayName("AC-11: 基準日以降で次に来る日を返す")
    @CsvSource(nullValues = "なし", value = {
            "2015-01-03, true,  2026-12-23, 2027-01-03",
            "2015-12-23, true,  2026-12-23, 2026-12-23",
            "2015-12-22, true,  2026-12-23, 2027-12-22",
            "2015-12-31, true,  2027-01-01, 2027-12-31",
            "2015-01-01, true,  2026-12-31, 2027-01-01",
            "2024-02-29, true,  2027-01-10, 2027-02-28",
            "2024-02-29, true,  2027-02-28, 2027-02-28",
            "2024-02-29, true,  2027-03-01, 2028-02-29",
            "2024-02-29, true,  2028-02-28, 2028-02-29",
            "2026-12-23, false, 2026-12-23, 2026-12-23",
            "2027-01-03, false, 2026-12-23, 2027-01-03",
            "2026-12-22, false, 2026-12-23, なし",
    })
    void 次に来る日(LocalDate date, boolean annually, LocalDate today, LocalDate expected) {
        assertThat(AnniversaryOccurrenceCalculator.nextOccurrence(date, annually, today).orElse(null))
                .isEqualTo(expected);
    }
}
