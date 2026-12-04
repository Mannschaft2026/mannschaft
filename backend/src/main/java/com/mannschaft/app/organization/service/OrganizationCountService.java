package com.mannschaft.app.organization.service;

import com.mannschaft.app.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 組織数を組織ドメイン内で取得する。 */
@Service
@RequiredArgsConstructor
public class OrganizationCountService {

    private final OrganizationRepository organizationRepository;

    @Transactional(readOnly = true)
    public long countOrganizations() {
        return organizationRepository.count();
    }
}
