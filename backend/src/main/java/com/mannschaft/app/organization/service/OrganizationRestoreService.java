package com.mannschaft.app.organization.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReasonCleanupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/** SYSTEM_ADMIN認可済みの組織復元を、理由消去のコミット後に行う。 */
@Service
@RequiredArgsConstructor
public class OrganizationRestoreService {

    private final OrganizationWaiverScopeLifecycleQuery lifecycleQuery;
    private final RecruitmentNoShowWaiverReasonCleanupService reasonCleanup;
    private final OrganizationRestoreTransaction restoreTransaction;

    /** 理由消去と復元はそれぞれの所有ドメインで確定する。外部TX内からは実行しない。 */
    public void restoreOrganization(Long orgId) {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(),
                "組織復元は外部トランザクション内から実行できません");
        ScopeClosureState state = lifecycleQuery.readCommittedState(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
        if (!state.deleted()) {
            throw new BusinessException(OrgErrorCode.ORG_006);
        }
        // 閉鎖世代を導入する前に削除された世代0には、より古い免除は存在しない。
        if (state.closureGeneration() != 0L) {
            reasonCleanup.eraseBeforeClosureGeneration(RecruitmentScopeType.ORGANIZATION, orgId, state.closureGeneration());
        }
        restoreTransaction.restore(orgId, state.closureGeneration());
    }
}
