package com.mannschaft.app.organization.service;

import com.mannschaft.app.notification.credit.service.NotificationCreditOrganizationScopeLock;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationCreditOrganizationScopeLockAdapter implements NotificationCreditOrganizationScopeLock {
    private final OrganizationRepository organizations;

    /** 組織の閉鎖と並行する際に最新状態を読み、呼び出し側の取引に共有ロックを保持する。 */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<String> lockActiveSlugById(Long organizationId) {
        return organizations.findByIdForShare(organizationId)
                .filter(organization -> organization.getLifecycleStatus() == OrganizationEntity.LifecycleStatus.ACTIVE
                        && organization.getArchivedAt() == null)
                .map(OrganizationEntity::getSlug);
    }
}
