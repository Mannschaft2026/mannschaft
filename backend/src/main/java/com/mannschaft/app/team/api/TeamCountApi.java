package com.mannschaft.app.team.api;

import com.mannschaft.app.team.service.TeamCountService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** ランディングページ向けのチーム数公開窓口。 */
@Component
@RequiredArgsConstructor
public final class TeamCountApi {

    private final TeamCountService teamCountService;

    public long countTeams() {
        return teamCountService.countTeams();
    }
}
