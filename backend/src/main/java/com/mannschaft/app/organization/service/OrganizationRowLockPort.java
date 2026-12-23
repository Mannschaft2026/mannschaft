package com.mannschaft.app.organization.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 組織行の PESSIMISTIC_WRITE を、ほかのドメインの更新トランザクションから取るための公開 port（陣 A4-7 T1）。
 *
 * <p>template ドメインの組織モジュールの切替は、有効件数の上限（無料プラン 10）を「件数の数え → 保存」で守る。
 * 一意制約では守れないので、同じ組織の切替どうしを、親である組織行のロックで直列化する（陣立て書 §2-2-5）。
 * 他ドメインの Repository を直接使わない（原則 D-5）ため、既存の {@code OrganizationRepository#findByIdForUpdate} を本 port 経由で呼ぶ。
 * 呼び出し側のトランザクションに参加する（{@link Propagation#MANDATORY}）。</p>
 */
@Service
@RequiredArgsConstructor
public class OrganizationRowLockPort {

    private final OrganizationRepository organizationRepository;

    /**
     * 組織行をロックする。論理削除済み・不存在は {@code ORG_001}。
     *
     * @param organizationId 組織 ID
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForModuleChange(Long organizationId) {
        organizationRepository.findByIdForUpdate(organizationId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }
}
