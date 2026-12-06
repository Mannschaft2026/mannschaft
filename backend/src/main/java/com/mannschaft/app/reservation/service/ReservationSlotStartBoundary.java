package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.timezone.TeamTimezoneResolver;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 予約枠の「開始がまだ未来か」を判定する、再開時の下限の共通判定（陣 A2b・{@code BackgroundFeatureMode} 第二の型）。
 *
 * <p>予約リマインド・仮押さえ失効の申込者通知・キャンセル待ちの空き通知は、いずれも「これから来る枠」についての
 * 知らせであり、<b>枠開始を過ぎた後に送る意味は原理的に無い</b>。未処理フラグ＋上限だけで対象を絞る処理は、
 * 停止や障害を跨いで再開した瞬間に溜まった過去分を一度に吐き出すため、業務的に意味のある境界
 * 「枠開始がまだ未来であること」を下限として持たせる（前例: {@code RecruitmentReminderRepository#findSendableReminders}）。</p>
 *
 * <p>枠の {@code slot_date}/{@code start_time} はチームの壁時計なので、チームのタイムゾーンで瞬間へ直して
 * 注入 {@code Clock} の瞬間と比べる（{@link ReservationWaitlistService#purgeExpiredWaiting} と同じ基準）。
 * DST の欠落区間に入る壁時計は存在しない時刻なので、{@link TeamTimezoneResolver#toInstant} が例外にする。
 * その場合は {@link LocalDateTime#atZone} の規則（欠落ぶん後ろへずらす）で瞬間を決める。開始時刻の大小比較
 * だけに使う値であり、欠落区間の長さ（通常 1 時間）以上に判定が動くことはない。</p>
 */
final class ReservationSlotStartBoundary {

    private ReservationSlotStartBoundary() {
    }

    /**
     * 枠開始が {@code now} より後（まだ始まっていない）なら {@code true}。
     *
     * @param resolver  チーム TZ の解決器
     * @param slotDate  枠の日付（チームの壁時計）
     * @param startTime 枠の開始時刻（チームの壁時計）
     * @param zone      チームのタイムゾーン（解決済み）
     * @param now       現在の瞬間（注入 Clock 由来）
     */
    static boolean startsAfter(TeamTimezoneResolver resolver, LocalDate slotDate, LocalTime startTime,
                               ZoneId zone, Instant now) {
        return startInstant(resolver, slotDate, startTime, zone).isAfter(now);
    }

    private static Instant startInstant(TeamTimezoneResolver resolver, LocalDate slotDate, LocalTime startTime,
                                        ZoneId zone) {
        try {
            return resolver.toInstant(slotDate, startTime, zone);
        } catch (DateTimeException gap) {
            return LocalDateTime.of(slotDate, startTime).atZone(zone).toInstant();
        }
    }

    /** チームの TZ が解決できなかったときの既定（{@link TeamTimezoneResolver#DEFAULT_TIMEZONE}）。 */
    static ZoneId defaultZone() {
        return ZoneId.of(TeamTimezoneResolver.DEFAULT_TIMEZONE);
    }
}
