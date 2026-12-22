package com.mannschaft.app.advertising.campaign.service;

import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.entity.AdPushDelivery;
import com.mannschaft.app.advertising.campaign.event.AdPushDeliveryRequestedEvent;
import com.mannschaft.app.advertising.campaign.repository.AdPushDeliveryRepository;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * F09.17 Phase 11-b ε-B プッシュ通知チャネル配信サービス。
 *
 * <p>処理の流れ:</p>
 * <ol>
 *   <li>{@link NotificationService#createNotification} で通知行を作成
 *       （sourceType=ADVERTISER_CAMPAIGN、scopeType=SYSTEM、priority=LOW）</li>
 *   <li>本文先頭に {@code 【広告】} プレフィックスを強制付与（景品表示法対応）</li>
 *   <li>{@code ad_push_deliveries} に履歴を 1 行追加</li>
 *   <li>{@link NotificationDispatchService#dispatch} で WebSocket / WebPush 配信
 *       （opt-out 設定確認・PushSubscription 取得は dispatch 内部で実施）。
 *       非同期で即座に配信が始まるため、通知行と履歴の INSERT が済んでから最後に呼ぶ</li>
 * </ol>
 *
 * <h2>呼び出し境界（CMP-261002-1603）</h2>
 * <p>{@link #deliver} は通知の作成・確定こそが本体のメソッドであり、通知行と {@code ad_push_deliveries} 履歴を
 * 1トランザクションで原子的に記録する。<b>配信トランザクション（{@code AdCampaignDeliveryDispatcher#deliverForUser}）の
 * 内側から呼んではならない</b>。配信トランザクションの内側では {@link #requestDelivery} で配送要求を publish し、
 * {@code AdPushDeliveryListener}（{@code AFTER_COMMIT}）が {@link #deliver} を呼ぶ。通知トランザクション境界の番人では
 * 本クラスを「自身のみ対象外」（呼び出し元は判定する）に置いており、業務TXから {@link #deliver} を呼ぶ呼び出し元は
 * {@code TX_NOTIFY_VIA_DELEGATE} として挙がる。</p>
 *
 * <p>{@code NotificationService.createNotification} が visibility deny で {@code null}
 * を返した場合は配信スキップとして false を返す。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdPushChannelService {

    /** YYYY-MM (パーティショニング用 month_key) */
    private static final DateTimeFormatter MONTH_KEY_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    /** 通知 sourceType. F02.6 AnnouncementSourceType と同名だが NotificationSourceType 側は独立。 */
    static final String NOTIFICATION_SOURCE_TYPE = "ADVERTISER_CAMPAIGN";

    /** 通知種別。F04.3 NotificationType 文字列。 */
    static final String NOTIFICATION_TYPE = "ADVERTISER_AD";

    private final NotificationService notificationService;
    private final NotificationDispatchService dispatchService;
    private final AdPushDeliveryRepository deliveryRepository;
    private final MessageSource messageSource;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 1 ユーザーへのプッシュ通知の配送要求を発行する（配信トランザクションの内側から呼ぶ入口）。
     *
     * <p>実配送は配信トランザクションのコミット後に {@code AdPushDeliveryListener} が {@link #deliver} で行う。
     * 戻り値は「配送要求を受け付けた」ことを表し、チャネル単位の受付数として FreqCap / claim の返却判定に使われる
     * （是正前に {@link #deliver} が {@code false} を返したのは visibility deny のときだけだが、
     * {@code ADVERTISER_CAMPAIGN} は ReferenceType に解決できず fail-soft で常に通過するため、
     * 実際に {@code false} になる経路は無かった）。</p>
     *
     * <p>サービス API にエンティティを露出しないため ID で受け取る（D-1 API 境界）。</p>
     *
     * @param campaignId キャンペーンID
     * @param channelId  PUSH チャネル設定ID（locale 解決済の単一行）
     * @param userId     受信者
     * @return 配送要求を受け付けたら true
     */
    public boolean requestDelivery(UUID campaignId, UUID channelId, Long userId) {
        if (campaignId == null || channelId == null || userId == null) {
            throw new IllegalArgumentException("campaignId, channelId, userId は必須です");
        }
        eventPublisher.publishEvent(new AdPushDeliveryRequestedEvent(campaignId, channelId, userId));
        return true;
    }

    /**
     * 1 ユーザーに 1 件のプッシュ通知を配信する（{@code AdPushDeliveryListener} から呼ぶ。業務TXの内側から呼ばない）。
     *
     * @param campaign キャンペーン本体
     * @param channel  PUSH チャネル設定（locale 解決済の単一行）
     * @param userId   受信者
     * @return 配信に成功したら true、visibility deny 等でスキップしたら false
     */
    @Transactional
    public boolean deliver(AdMessagingCampaign campaign,
                           AdMessagingCampaignChannel channel,
                           Long userId) {
        if (campaign == null || channel == null || userId == null) {
            throw new IllegalArgumentException("campaign, channel, userId は必須です");
        }

        // Issue #2715 CMP-055 ロットC-6: channel は locale 解決済の単一行のため、そのロケールで
        // フォールバック文言（subject 未設定時）と広告プレフィックスを組み立てる。
        Locale locale = Locale.forLanguageTag(channel.getLocale() != null ? channel.getLocale() : "ja");
        String defaultTitle = messageSource.getMessage(
                "notification.advertising.push.defaultTitle", null, "新しい広告", locale);
        String adBodyPrefix = messageSource.getMessage(
                "notification.advertising.push.bodyPrefix", null, "【広告】", locale);
        String title = channel.getSubject() != null ? channel.getSubject() : defaultTitle;
        String rawBody = channel.getBodyMarkdown() != null ? channel.getBodyMarkdown() : "";
        String body = rawBody.startsWith(adBodyPrefix) ? rawBody : adBodyPrefix + rawBody;

        // 通知行を作成（NotificationService 内部の visibility ガードは ADVERTISER_CAMPAIGN が
        // ReferenceType に解決できないため fail-soft で通過する設計）。
        // sourceId は ad_messaging_campaigns.id の MSB を BIGINT 化（既存 source_id は BIGINT のため）。
        long sourceIdSeed = campaign.getId().getLeastSignificantBits() & Long.MAX_VALUE;

        NotificationEntity entity = notificationService.createNotification(
                userId,
                NOTIFICATION_TYPE,
                NotificationPriority.LOW,
                title,
                body,
                NOTIFICATION_SOURCE_TYPE,
                sourceIdSeed,
                NotificationScopeType.SYSTEM,
                campaign.getAdvertiserAccountId(),
                /* actionUrl */ null,
                /* actorId   */ null,
                /* organizationId */ campaign.getScopeId());

        if (entity == null) {
            log.debug("AD_PUSH_SKIPPED reason=VISIBILITY_DENY userId={} campaignId={}",
                    userId, campaign.getId());
            return false;
        }

        // ad_push_deliveries に履歴
        LocalDateTime now = LocalDateTime.now();
        AdPushDelivery delivery = AdPushDelivery.builder()
                .campaignId(campaign.getId())
                .userId(userId)
                .notificationId(entity.getId())
                .deliveredAt(now)
                .monthKey(now.format(MONTH_KEY_FMT))
                .build();
        deliveryRepository.save(delivery);

        // WebSocket / WebPush へ配信（非同期）。通知行と履歴の INSERT が済んでから最後に呼ぶ
        // （CMP-261002-1603。是正前は履歴保存の前に呼んでおり、保存失敗でロールバックしても Push だけ届いた）。
        dispatchService.dispatch(entity);

        log.info("AD_PUSH_DELIVERED campaignId={} userId={} notificationId={}",
                campaign.getId(), userId, entity.getId());
        return true;
    }
}
