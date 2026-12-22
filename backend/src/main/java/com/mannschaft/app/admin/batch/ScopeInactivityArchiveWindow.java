package com.mannschaft.app.admin.batch;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;

/** 非活動判定に使用する JST の業務日と境界。呼び出し元への接続は未実施。 */
public final class ScopeInactivityArchiveWindow {
    private static final LocalDateTime NO_LOGIN = LocalDateTime.of(1970, 1, 1, 0, 0);
    private final LocalDateTime now;

    private ScopeInactivityArchiveWindow(Clock clock) {
        this.now = LocalDateTime.ofInstant(Objects.requireNonNull(clock).instant(),
                UserZoneLocalDateTimeParser.SERVER_ZONE);
    }

    public static ScopeInactivityArchiveWindow from(Clock clock) {
        return new ScopeInactivityArchiveWindow(clock);
    }

    public LocalDate businessDate() {
        return now.toLocalDate();
    }

    public LocalDateTime cutoff() {
        return now.minusMonths(12);
    }

    public boolean isInactive(LocalDateTime latestLogin) {
        LocalDateTime effectiveLogin = latestLogin == null ? NO_LOGIN : latestLogin;
        // 試練用の未配線骨格。等号の扱いは red の対象。
        return !effectiveLogin.isAfter(cutoff());
    }
}
