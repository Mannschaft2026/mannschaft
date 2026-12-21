package com.mannschaft.app.organization.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.event.OrganizationReopenedEvent;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 理由消去済みの閉鎖世代に対し、組織復元と再開イベント発行を所有TXで行う。 */
@Slf4j
@Service
@RequiredArgsConstructor
class OrganizationRestoreTransaction {

    private final OrganizationRepository organizationRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    void restore(Long orgId, long generation) {
        if (organizationRepository.restoreById(orgId, generation) != 1) {
            throw new BusinessException(OrgErrorCode.ORG_006);
        }
        // 復元前の PENDING は再開イベントの既存処理で片付ける。
        eventPublisher.publishEvent(new OrganizationReopenedEvent(orgId));
        log.info("組織復元完了: orgId={}", orgId);
    }
}
