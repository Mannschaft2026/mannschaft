package com.mannschaft.app.admin.policy;

import com.mannschaft.app.admin.service.FeatureFlagService;

import java.util.Optional;

/** 手動バッチの機能フラグを管理ドメインで判定する。 */
public final class BackgroundFeaturePolicyEvaluator {
    private final FeatureFlagService featureFlagService;

    public BackgroundFeaturePolicyEvaluator(FeatureFlagService featureFlagService) {
        this.featureFlagService = featureFlagService;
    }

    public Optional<String> manualExecutionRejection(String[] gateKeys) {
        // gateKeys は AND。1 つでも無効なら、そのキーを名指しして拒否する。
        for (String key : gateKeys) {
            // 行が無い未知キーは isEnabled が false を返す＝フェイルクローズ。
            if (!featureFlagService.isEnabled(key)) {
                return Optional.of(
                        "フィーチャーフラグ " + key + " が無効のため実行できません。"
                                + "実行するには管理コンソールで当該フラグを有効化してください。");
            }
        }
        return Optional.empty();
    }
}
