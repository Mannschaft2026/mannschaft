package com.mannschaft.app.admin;

import com.mannschaft.app.notification.fanout.FanoutMessageKind;

import java.time.Duration;
import java.time.Instant;

/**
 * メンテナンスの事前通知を送る回（CMP-261224-2207 第4陣）。
 *
 * <p>文言は回とモードの組ごとに {@link FanoutMessageKind} へ置く。引数は予定の題名だけで、
 * 日時と運営の本文は渡さない。</p>
 */
public enum MaintenanceNoticeRound {
    /** 登録時（予定ごとに1回）。 */
    REGISTERED(null, FanoutMessageKind.MAINTENANCE_REGISTERED_READ_ONLY,
            FanoutMessageKind.MAINTENANCE_REGISTERED_FULL),
    /** 開始の24時間前。 */
    DAY_BEFORE(Duration.ofHours(24), FanoutMessageKind.MAINTENANCE_DAY_BEFORE_READ_ONLY,
            FanoutMessageKind.MAINTENANCE_DAY_BEFORE_FULL),
    /** 開始の1時間前。 */
    HOUR_BEFORE(Duration.ofHours(1), FanoutMessageKind.MAINTENANCE_HOUR_BEFORE_READ_ONLY,
            FanoutMessageKind.MAINTENANCE_HOUR_BEFORE_FULL);

    /** 回の時刻を過ぎても送る遅れの上限（ちょうどは送る）。これより遅いと相対表現が誤りになる。 */
    public static final Duration ALLOWED_DELAY = Duration.ofMinutes(30);

    private final Duration leadTime;
    private final FanoutMessageKind readOnlyKind;
    private final FanoutMessageKind fullKind;

    MaintenanceNoticeRound(Duration leadTime, FanoutMessageKind readOnlyKind, FanoutMessageKind fullKind) {
        this.leadTime = leadTime;
        this.readOnlyKind = readOnlyKind;
        this.fullKind = fullKind;
    }

    /** 開始の何時間前の回か。登録時の回は null。 */
    public Duration leadTime() {
        return leadTime;
    }

    /**
     * この回を {@code now} に送るべきか。
     *
     * @param startsAt     開始日時
     * @param registeredAt 予定を登録した時刻（null なら登録時の回は送らない）
     * @param decidedAt    開始日時を最後に決めた時刻（null は十分前とみなす）。回の時刻がこれ以前なら送らない
     * @param now          現在の時刻
     */
    public boolean isDue(Instant startsAt, Instant registeredAt, Instant decidedAt, Instant now) {
        Instant dueAt;
        if (leadTime == null) {
            dueAt = registeredAt;
        } else {
            dueAt = startsAt.minus(leadTime);
            if (decidedAt != null && !dueAt.isAfter(decidedAt)) {
                return false;
            }
        }
        return dueAt != null && now.isBefore(startsAt)
                && !now.isBefore(dueAt) && !now.isAfter(dueAt.plus(ALLOWED_DELAY));
    }

    /** この回を、そのモードの予定について知らせる文言の種別。 */
    public FanoutMessageKind messageKind(MaintenanceMode mode) {
        return switch (mode) {
            case READ_ONLY -> readOnlyKind;
            case MAINTENANCE -> fullKind;
        };
    }
}
