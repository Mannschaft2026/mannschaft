package com.mannschaft.app.shift;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * シフト表の自動アーカイブとアーカイブ解除が共有する、期間終了からの猶予日数の定義（CMP-261203-1211 PR-2）。
 *
 * <p>自動アーカイブ（毎日 3:00・JST）は {@code endDate < today(JST) - ARCHIVE_AFTER_DAYS} の PUBLISHED を ARCHIVED にする。
 * アーカイブ解除ができるのは、同じ式の否定、すなわち {@code endDate >= today(JST) - ARCHIVE_AFTER_DAYS} のあいだだけ
 * （マスター裁定: 期間終了から 7 日以内）。同じ定数・同じ基準日から導くので、「自動アーカイブされる日」と「解除できなくなる日」が
 * 食い違わない（解除した直後にバッチが再びアーカイブする、あるいは永久に解除できない日が生じない）。この定数を他所で
 * 二重に定義してはならない。</p>
 */
public final class ShiftArchivePolicy {

    /** 期間終了からこの日数を超えると自動アーカイブされ、アーカイブ解除もできなくなる。 */
    public static final int ARCHIVE_AFTER_DAYS = 7;

    /** 基準日（今日）を数えるタイムゾーン。 */
    public static final ZoneId ZONE = UserZoneLocalDateTimeParser.SERVER_ZONE;

    private ShiftArchivePolicy() {
    }

    /** 自動アーカイブの基準日。{@code endDate} がこれより前のシフト表が自動アーカイブの対象。 */
    public static LocalDate archiveCutoff(LocalDate today) {
        return today.minusDays(ARCHIVE_AFTER_DAYS);
    }

    /** アーカイブ解除の期限内か（期間終了が基準日以降。基準日ちょうどは期限内）。 */
    public static boolean isUnarchivable(LocalDate endDate, LocalDate today) {
        return !endDate.isBefore(archiveCutoff(today));
    }
}
