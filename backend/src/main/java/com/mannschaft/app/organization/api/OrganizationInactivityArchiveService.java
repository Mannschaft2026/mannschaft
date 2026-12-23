package com.mannschaft.app.organization.api;

import com.mannschaft.app.common.event.ScopeInactivityArchivedEvent;
import com.mannschaft.app.membership.api.ScopeInactivityArchiveGuard;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Service
public class OrganizationInactivityArchiveService {
    private final ScopeInactivityArchiveGuard guard;
    private final OrganizationService organizations;
    private final ApplicationEventPublisher events;

    public OrganizationInactivityArchiveService(ScopeInactivityArchiveGuard guard, OrganizationService organizations,
            ApplicationEventPublisher events) {
        this.guard = guard;
        this.organizations = organizations;
        this.events = events;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public boolean archiveIfInactive(long organizationId, LocalDateTime cutoff, LocalDate paymentDate) {
        if (!guard.canArchive(ScopeType.ORGANIZATION, organizationId, cutoff, paymentDate)) {
            return false;
        }
        organizations.archiveOrganization(organizationId);
        events.publishEvent(new ScopeInactivityArchivedEvent(ScopeType.ORGANIZATION.name(), organizationId));
        return true;
    }
}
