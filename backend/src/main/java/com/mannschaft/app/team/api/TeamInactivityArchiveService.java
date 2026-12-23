package com.mannschaft.app.team.api;

import com.mannschaft.app.common.event.ScopeInactivityArchivedEvent;
import com.mannschaft.app.membership.api.ScopeInactivityArchiveGuard;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.team.service.TeamService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
public class TeamInactivityArchiveService {
    private final ScopeInactivityArchiveGuard guard;
    private final TeamService teams;
    private final ApplicationEventPublisher events;

    public TeamInactivityArchiveService(ScopeInactivityArchiveGuard guard, TeamService teams,
            ApplicationEventPublisher events) {
        this.guard = guard;
        this.teams = teams;
        this.events = events;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public boolean archiveIfInactive(long teamId, LocalDateTime cutoff) {
        if (!guard.canArchive(ScopeType.TEAM, teamId, cutoff, null)) {
            return false;
        }
        teams.archiveTeamDeferringAffiliationCleanup(teamId);
        events.publishEvent(new ScopeInactivityArchivedEvent(ScopeType.TEAM.name(), teamId));
        return true;
    }
}
