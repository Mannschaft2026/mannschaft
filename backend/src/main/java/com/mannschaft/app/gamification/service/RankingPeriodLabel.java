package com.mannschaft.app.gamification.service;

import com.mannschaft.app.gamification.PeriodType;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.IsoFields;

/**
 * ランキングの参照・集計で使う期間ラベルを生成する。
 * 週ラベルは暦年ではなくISO週基準年に従う。null入力は許容しない。
 */
final class RankingPeriodLabel {

    private RankingPeriodLabel() {
    }

    /** 週・月・年ごとの既存ラベル形式を維持する。 */
    static String build(PeriodType periodType, LocalDate date) {
        return switch (periodType) {
            case WEEKLY -> {
                int week = date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
                int year = date.get(IsoFields.WEEK_BASED_YEAR);
                yield String.format("%d-W%02d", year, week);
            }
            case MONTHLY -> date.format(DateTimeFormatter.ofPattern("yyyy-MM"));
            case YEARLY -> String.valueOf(date.getYear());
        };
    }
}
