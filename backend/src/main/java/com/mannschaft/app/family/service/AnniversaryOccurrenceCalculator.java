package com.mannschaft.app.family.service;

import java.time.LocalDate;
import java.time.MonthDay;
import java.util.Optional;

/**
 * 記念日が「次に来る日」の計算（CMP-261224-0933）。現在日を読まず、基準日を引数で受け取る純粋な関数だけを持つ。
 *
 * <p>月・日の大小を SQL で比べる方式は、期間が年をまたぐと一致しなくなる（12/23〜1/22 では「12月以上かつ1月以下」になる）。
 * 次に来る日を年月日で求めてから期間と比べれば、年の境目を特別扱いする必要がない。</p>
 */
final class AnniversaryOccurrenceCalculator {

    private AnniversaryOccurrenceCalculator() {
    }

    /**
     * 基準日以降で次に来る日を返す。
     *
     * <p>毎年の記念日は、登録した年を見ずに月日だけで決める。2/29 は、平年には 2/28 に来るものとする
     * （{@link MonthDay#atYear(int)} の規則）。</p>
     *
     * @param date           登録された日付
     * @param repeatAnnually 毎年繰り返すか
     * @param today          基準日
     * @return 次に来る日（基準日当日を含む）。繰り返さない記念日が過ぎていれば空
     */
    static Optional<LocalDate> nextOccurrence(LocalDate date, boolean repeatAnnually, LocalDate today) {
        if (!repeatAnnually) {
            return date.isBefore(today) ? Optional.empty() : Optional.of(date);
        }
        MonthDay monthDay = MonthDay.from(date);
        LocalDate thisYear = monthDay.atYear(today.getYear());
        return Optional.of(thisYear.isBefore(today) ? monthDay.atYear(today.getYear() + 1) : thisYear);
    }
}
