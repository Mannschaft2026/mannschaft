package com.mannschaft.app.advertising.campaign.event;

import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaign;
import com.mannschaft.app.advertising.campaign.entity.AdMessagingCampaignChannel;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignChannelRepository;
import com.mannschaft.app.advertising.campaign.repository.AdMessagingCampaignRepository;
import com.mannschaft.app.advertising.campaign.service.AdPushChannelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link AdPushDeliveryListener} 単体テスト（CMP-261002-1603）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AdPushDeliveryListener 単体テスト")
class AdPushDeliveryListenerTest {

    private static final UUID CAMPAIGN_ID = UUID.randomUUID();
    private static final UUID CHANNEL_ID = UUID.randomUUID();

    @Mock private AdMessagingCampaignRepository campaignRepository;
    @Mock private AdMessagingCampaignChannelRepository channelRepository;
    @Mock private AdPushChannelService pushChannelService;

    @InjectMocks private AdPushDeliveryListener listener;

    @Test
    @DisplayName("配信TXのコミット後に event-pool で動き、自身はトランザクションを持たない（deliver が1人ぶんの独立TXになる）")
    void コミット後に非同期で動く() throws Exception {
        Method m = AdPushDeliveryListener.class.getMethod("onAdPushDeliveryRequested", AdPushDeliveryRequestedEvent.class);
        assertThat(m.getAnnotation(TransactionalEventListener.class).phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(m.getAnnotation(Async.class).value()).isEqualTo("event-pool");
        assertThat(m.getAnnotation(Transactional.class)).isNull();
    }

    @Test
    @DisplayName("キャンペーン・チャネル設定を読み直して deliver を呼ぶ")
    void deliverを呼ぶ() {
        AdMessagingCampaign campaign = AdMessagingCampaign.builder().build();
        AdMessagingCampaignChannel channel = AdMessagingCampaignChannel.builder().build();
        given(campaignRepository.findById(CAMPAIGN_ID)).willReturn(Optional.of(campaign));
        given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(channel));

        listener.onAdPushDeliveryRequested(new AdPushDeliveryRequestedEvent(CAMPAIGN_ID, CHANNEL_ID, 42L));

        verify(pushChannelService).deliver(campaign, channel, 42L);
    }

    @Test
    @DisplayName("キャンペーンが見つからなければ送らない")
    void 見つからなければ送らない() {
        given(campaignRepository.findById(CAMPAIGN_ID)).willReturn(Optional.empty());
        given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(AdMessagingCampaignChannel.builder().build()));

        listener.onAdPushDeliveryRequested(new AdPushDeliveryRequestedEvent(CAMPAIGN_ID, CHANNEL_ID, 42L));

        verify(pushChannelService, never()).deliver(any(), any(), any());
    }

    @Test
    @DisplayName("配送の失敗はリスナー外へ漏らさない（ERROR ログで記録する）")
    void 失敗を漏らさない() {
        AdMessagingCampaign campaign = AdMessagingCampaign.builder().build();
        AdMessagingCampaignChannel channel = AdMessagingCampaignChannel.builder().build();
        given(campaignRepository.findById(CAMPAIGN_ID)).willReturn(Optional.of(campaign));
        given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(channel));
        willThrow(new IllegalStateException("db down")).given(pushChannelService).deliver(campaign, channel, 42L);

        assertThatCode(() -> listener.onAdPushDeliveryRequested(
                new AdPushDeliveryRequestedEvent(CAMPAIGN_ID, CHANNEL_ID, 42L)))
                .doesNotThrowAnyException();
    }
}
