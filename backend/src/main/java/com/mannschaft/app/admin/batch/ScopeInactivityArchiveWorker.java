package com.mannschaft.app.admin.batch;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationInactivityArchiveService;
import com.mannschaft.app.team.service.TeamInactivityArchiveService;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 対象1件を、休止状態を所有するドメインのトランザクションで処理する。 */
@Component
public class ScopeInactivityArchiveWorker {
    public enum Outcome {
        ARCHIVED,
        INELIGIBLE
    }

    private final TeamInactivityArchiveService teams;
    private final OrganizationInactivityArchiveService organizations;

    public ScopeInactivityArchiveWorker(TeamInactivityArchiveService teams, OrganizationInactivityArchiveService organizations) {
        this.teams = teams;
        this.organizations = organizations;
    }

    public Outcome archive(ScopeType scopeType, long scopeId, LocalDateTime cutoff, LocalDate paymentDate) {
        boolean archived = switch (scopeType) {
            case TEAM -> teams.archiveIfInactive(scopeId, cutoff);
            case ORGANIZATION -> organizations.archiveIfInactive(scopeId, cutoff, paymentDate);
        };
        return archived ? Outcome.ARCHIVED : Outcome.INELIGIBLE;
    }
}
