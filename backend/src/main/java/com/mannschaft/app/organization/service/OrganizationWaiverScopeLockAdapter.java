package com.mannschaft.app.organization.service;

import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.recruitment.service.OrganizationWaiverScopeLock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 欠席免除の確定TXで、操作スコープの行を共有ロックし閉鎖世代を取得する。 */
@Service
@RequiredArgsConstructor
public class OrganizationWaiverScopeLockAdapter implements OrganizationWaiverScopeLock {

    private final OrganizationRepository organizationRepository;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Long lockForWaiver(Long scopeId) {
        return organizationRepository.findByIdForShare(scopeId)
                .map(OrganizationEntity::getClosureGeneration)
                .orElse(null);
    }
}
