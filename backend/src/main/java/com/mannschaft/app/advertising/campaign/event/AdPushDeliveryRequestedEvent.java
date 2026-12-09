package com.mannschaft.app.advertising.campaign.event;

import java.util.UUID;

/**
 * F09.17 Phase 11-b ε-B 広告プッシュ通知の配送要求イベント（CMP-261002-1603）。
 *
 * <p>{@code AdCampaignDeliveryDispatcher#deliverForUser}（ユーザー1人ぶんの配信トランザクション・
 * {@code REQUIRES_NEW}）の内側では {@code AdPushChannelService#requestDelivery} が本イベントを publish
 * するだけに留める。通知行の作成・WebSocket / WebPush 配信・{@code ad_push_deliveries} 履歴の記録は
 * {@code AdPushDeliveryListener}（{@code AFTER_COMMIT}）が {@code AdPushChannelService#deliver} を呼んで行う。</p>
 *
 * <p>載せるのは ID だけ（キャンペーン・チャネル設定はリスナーが読み直す）。日時型は載せない
 * （{@code DateTimeAndZoneGuardTest}）。</p>
 *
 * @param campaignId キャンペーンID
 * @param channelId  PUSH チャネル設定ID（受信者のロケールで解決済みの単一行）
 * @param userId     受信者
 */
public record AdPushDeliveryRequestedEvent(UUID campaignId, UUID channelId, Long userId) {
}
