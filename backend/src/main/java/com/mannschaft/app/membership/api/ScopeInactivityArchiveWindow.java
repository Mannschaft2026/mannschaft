package com.mannschaft.app.membership.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.modulith.NamedInterface;

/** 非活動判定に使用する JST の業務日と、暦の12か月を引いた境界の瞬間。 */
@NamedInterface("scope-inactivity-archive")
public record ScopeInactivityArchiveWindow(LocalDate businessDate, Instant cutoff) {
    private static final Instant NO_LOGIN =
            LocalDate.of(1970, 1, 1).atStartOfDay(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();

    public static ScopeInactivityArchiveWindow from(Clock clock) {
        var now = clock.instant().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE);
        return new ScopeInactivityArchiveWindow(now.toLocalDate(), now.minusMonths(12).toInstant());
    }

    public static boolean isInactive(Instant latestLogin, Instant cutoff) {
        Instant effectiveLogin = latestLogin == null ? NO_LOGIN : latestLogin;
        return effectiveLogin.isBefore(cutoff);
    }
}
