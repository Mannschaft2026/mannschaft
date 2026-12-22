package com.mannschaft.app.organization.api;

import com.mannschaft.app.organization.service.OrganizationCountService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** ランディングページ向けの組織数公開窓口。 */
@Component
@RequiredArgsConstructor
public final class OrganizationCountApi {

    private final OrganizationCountService organizationCountService;

    public long countOrganizations() {
        return organizationCountService.countOrganizations();
    }
}
