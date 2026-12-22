package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.ConsumptionSummaryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 消化サマリの段取り役。認可と他ドメインのfeature確認をTX外で済ませる。
 * 計算は別BeanのService proxyを通し、shiftbudgetだけのreadOnly TXで行う。
 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetSummaryFacade {

    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetSummaryAccessPolicy policy;
    private final ShiftBudgetSummaryService summaryService;

    public ConsumptionSummaryResponse getConsumptionSummary(Long organizationId, Long allocationId) {
        featureService.requireEnabled(organizationId);
        boolean budgetAdmin = requireViewAndDetectAdmin(organizationId);
        return summaryService.getConsumptionSummary(organizationId, allocationId, budgetAdmin);
    }

    /** 集計前と表示直前に同じ実組織の認可を適用する（業務 TX 外）。 */
    public boolean requireViewAndDetectAdmin(Long organizationId) {
        return policy.requireViewAndDetectAdmin(SecurityUtils.getCurrentUserId(), organizationId);
    }
}
