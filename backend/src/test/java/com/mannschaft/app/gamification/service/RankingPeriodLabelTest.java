package com.mannschaft.app.gamification.service;

import com.mannschaft.app.gamification.PeriodType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/**
 * ランキング期間ラベルの共通処理と既存公開経路の契約を固定する。
 * 既存公開経路はリファクタリング前から成立する characterization test とする。
 */
class RankingPeriodLabelTest {

    @Test
    void null入力_既存と同じNullPointerExceptionを返す() {
        var service = new GamificationRankingService(null, null);

        assertThatNullPointerException().isThrownBy(() -> RankingPeriodLabel.build(null, LocalDate.of(2021, 1, 1)));
        assertThatNullPointerException().isThrownBy(() -> service.buildPeriodLabel(null, LocalDate.of(2021, 1, 1)));
        for (PeriodType periodType : PeriodType.values()) {
            assertThatNullPointerException().isThrownBy(() -> RankingPeriodLabel.build(periodType, null));
            assertThatNullPointerException().isThrownBy(() -> service.buildPeriodLabel(periodType, null));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "WEEKLY,2021-01-01,2020-W53",
            "WEEKLY,2021-01-03,2020-W53",
            "WEEKLY,2021-01-04,2021-W01",
            "WEEKLY,2018-12-31,2019-W01",
            "WEEKLY,2026-03-25,2026-W13",
            "MONTHLY,2021-01-01,2021-01",
            "MONTHLY,2024-02-29,2024-02",
            "MONTHLY,2026-12-31,2026-12",
            "YEARLY,2018-12-31,2018",
            "YEARLY,2021-01-01,2021"
    })
    void 期間種別と年跨ぎ境界_共通処理と既存公開経路が同じラベルを返す(
            PeriodType periodType, LocalDate date, String expected) {
        var service = new GamificationRankingService(null, null);

        assertThat(RankingPeriodLabel.build(periodType, date)).isEqualTo(expected);
        assertThat(service.buildPeriodLabel(periodType, date)).isEqualTo(expected);
    }
}
