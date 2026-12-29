package com.mannschaft.app.webhook.service;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 送信 Webhook を動かしてよいかの判定（F09.9）。
 *
 * <p>範囲外機能をまとめて閉じるキーと、宛先の画面・API を閉じる機能別のキーの、どちらか一方でも閉じていれば動かさない。
 * 機能を止めたのに外への送信だけが続くのを防ぐため、記録も送信も同じ判定を使う。定期処理は
 * {@code WebhookDeliveryBatch} の {@code @BackgroundFeaturePolicy} に同じ2つのキーを並べている。</p>
 */
@Component
@RequiredArgsConstructor
public class WebhookDeliveryGate {

    private static final String WEBHOOK_SYNC_KEY = "FEATURE_WEBHOOK_SYNC_ENABLED";

    private final ExtendedScopeGate extendedScopeGate;
    private final FeatureFlagService featureFlagService;

    public boolean isOpen() {
        return extendedScopeGate.isOpen() && featureFlagService.isEnabled(WEBHOOK_SYNC_KEY);
    }

    public boolean isClosed() {
        return !isOpen();
    }
}
