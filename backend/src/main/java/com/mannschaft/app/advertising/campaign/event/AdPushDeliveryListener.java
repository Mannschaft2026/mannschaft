package com.mannschaft.app.advertising.campaign.event;

import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignChannelRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.service.AdPushChannelService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * F09.17 Phase 11-b ε-B 広告プッシュ通知の配送リスナー（CMP-261002-1603）。
 *
 * <h2>是正前の欠陥</h2>
 * <p>是正前は {@code AdCampaignDeliveryDispatcher#deliverForUser}（ユーザー1人ぶんの {@code REQUIRES_NEW}）の
 * 内側から {@code AdPushChannelService#deliver}（{@code REQUIRED}）を同期で呼び、配信トランザクションに参加したまま
 * 通知行・履歴を作っていた。{@code AdPushChannelService} は通知トランザクション境界の番人でクラス単位の
 * 監査済み例外に置かれており、この呼び出し元の形が番人から見えていなかった。実害は2つあった:</p>
 * <ul>
 *   <li>{@code dispatch} は {@code @Async} で即座に配信を始めるため、配信トランザクションのコミットが失敗すると
 *       通知行も履歴も無いのに Push だけが届いていた。</li>
 *   <li>プッシュの失敗は {@code deliverChannel} の try/catch で「そのチャネルだけ 0 件」として握られるが、
 *       プロキシ越しの例外で配信トランザクションに rollback-only が立つため、同じユーザーへ先に配信した
 *       お知らせ等の記録まで巻き戻っていた。</li>
 * </ul>
 *
 * <h2>是正後</h2>
 * <p>配信トランザクションの内側では {@link AdPushDeliveryRequestedEvent} を publish するだけにし、
 * 本リスナーがコミット後（{@code AFTER_COMMIT}）に {@code event-pool} で {@link AdPushChannelService#deliver} を呼ぶ。
 * リスナー自身はトランザクションを持たないので、{@code deliver} はユーザー1人ぶんの独立トランザクションになり、
 * 失敗しても他チャネルの配信記録を巻き戻さない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdPushDeliveryListener {

    private final AdMessagingCampaignRepository campaignRepository;
    private final AdMessagingCampaignChannelRepository channelRepository;
    private final AdPushChannelService pushChannelService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "広告配信の停止は発生元の AdCampaignDeliveryWorker が FEATURE_PROMOTION_ENABLED / "
                    + "FEATURE_EXTENDED_SCOPE_ENABLED で行う。本リスナーは配信済みと記録したユーザー1人ぶんの"
                    + "プッシュを届ける後段であり、ここだけ止めると配信記録（claim・FreqCap 消費）と実配信が食い違うため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAdPushDeliveryRequested(AdPushDeliveryRequestedEvent event) {
        try {
            AdMessagingCampaign campaign = campaignRepository.findById(event.campaignId()).orElse(null);
            AdMessagingCampaignChannel channel = channelRepository.findById(event.channelId()).orElse(null);
            if (campaign == null || channel == null) {
                log.error("AD_PUSH_FAILED reason=NOT_FOUND campaignId={} channelId={} userId={}",
                        event.campaignId(), event.channelId(), event.userId());
                return;
            }
            pushChannelService.deliver(campaign, channel, event.userId());
        } catch (Exception e) {
            // 非同期配送失敗の監査記録。catch は配信TX外なので rollback で消えない。
            log.error("AD_PUSH_FAILED campaignId={} channelId={} userId={}",
                    event.campaignId(), event.channelId(), event.userId(), e);
        }
    }
}
