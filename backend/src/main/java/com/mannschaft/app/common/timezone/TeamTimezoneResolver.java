package com.mannschaft.app.common.timezone;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.team.api.TeamTimezoneResolverApi;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Map;

/** チームのタイムゾーン解決と壁時計変換の既存呼び出しを維持する。 */
@Component
@TransitionalBridge(reason = "既存のチームタイムゾーン解決の呼び出し元との互換性を維持するため", removalLane = "L5")
public class TeamTimezoneResolver {

    public static final String DEFAULT_TIMEZONE = TeamTimezoneResolverApi.DEFAULT_TIMEZONE;

    private final TeamTimezoneResolverApi resolver;

    public TeamTimezoneResolver(TeamTimezoneResolverApi resolver) {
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
        return toInstant(date, time, resolveZone(teamId));
    }
}
