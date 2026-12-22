package com.mannschaft.app.budget.api;

import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import com.mannschaft.app.budget.repository.BudgetConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/** シフト予算の閾値警告に使う組織のワークフロー設定を予算所有側で読む。 */
@Service
@NamedInterface("shift-budget-threshold")
@RequiredArgsConstructor
public class ShiftBudgetThresholdConfigApi {
    private final BudgetConfigRepository configs;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<Long> findWorkflowTemplateId(long organizationId) {
        return configs.findByScopeTypeAndScopeId("ORGANIZATION", organizationId)
                .map(BudgetConfigEntity::getOverLimitWorkflowId);
    }
}
