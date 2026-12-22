package com.mannschaft.app.team.api;

import com.mannschaft.app.team.service.TeamTimezoneResolver;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Map;

/** チームのタイムゾーン解決と壁時計変換の公開窓口。 */
@Component
public final class TeamTimezoneResolverApi {

    public static final String DEFAULT_TIMEZONE = TeamTimezoneResolver.DEFAULT_TIMEZONE;

    private final TeamTimezoneResolver resolver;

    public TeamTimezoneResolverApi(TeamTimezoneResolver resolver) {
        this.resolver = resolver;
    }

    public ZoneId resolveZone(Long teamId) {
        return resolver.resolveZone(teamId);
    }

    public Map<Long, ZoneId> resolveZones(Collection<Long> teamIds) {
        return resolver.resolveZones(teamIds);
    }

    public Instant toInstant(LocalDate date, LocalTime time, ZoneId zone) {
        return resolver.toInstant(date, time, zone);
    }

    public Instant toInstant(Long teamId, LocalDate date, LocalTime time) {
        return resolver.toInstant(teamId, date, time);
    }
}
