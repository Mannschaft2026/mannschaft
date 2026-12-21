package com.mannschaft.app.admin.api;

import com.mannschaft.app.admin.policy.BackgroundFeaturePolicyEvaluator;
import com.mannschaft.app.admin.service.FeatureFlagService;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 手動バッチの機能フラグ判定を公開する窓口。 */
@Service
public final class BackgroundFeaturePolicyEvaluatorApi {
    private final BackgroundFeaturePolicyEvaluator evaluator;

    public BackgroundFeaturePolicyEvaluatorApi(FeatureFlagService featureFlagService) {
        this.evaluator = new BackgroundFeaturePolicyEvaluator(featureFlagService);
    }

    /** 宣言順で最初の無効フラグの拒否理由を返す。 */
    public Optional<String> manualExecutionRejection(String[] gateKeys) {
        return evaluator.manualExecutionRejection(gateKeys);
    }
}
