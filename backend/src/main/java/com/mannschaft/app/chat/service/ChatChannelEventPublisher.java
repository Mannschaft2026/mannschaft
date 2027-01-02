package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.ChatChannelEventPayload;
import com.mannschaft.app.common.websocket.StompAccessInvalidatedEvent;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

/**
 * F04.2.1 §3.10.1: チャンネル状態変化イベントを STOMP で配信する。
 * <p>
 * 送信先トピック: {@code /topic/channels/{channelId}/events}
 * </p>
 * <p>
 * フロントエンドはこのトピックを購読し、受信したイベント種別に応じて
 * タブの自動クローズ・無効化を行う（F04.2.1 §3.10）。
 * </p>
 */
@Service
public class ChatChannelEventPublisher {

    private static final String DESTINATION_FORMAT = "/topic/channels/%d/events";

    private final SimpMessagingTemplate messagingTemplate;
    private final ApplicationEventPublisher applicationEventPublisher;

    public ChatChannelEventPublisher(SimpMessagingTemplate messagingTemplate,
                                     ApplicationEventPublisher applicationEventPublisher) {
        this.messagingTemplate = messagingTemplate;
        this.applicationEventPublisher = applicationEventPublisher;
    }

    /**
     * メンバーがチャンネルから kick されたことを通知する。
     *
     * @param channelId    対象チャンネルID
     * @param kickedUserId kick されたユーザーID
     */
    public void publishMemberKicked(Long channelId, Long kickedUserId) {
        send(channelId, ChatChannelEventPayload.memberKicked(kickedUserId));
        // CMP-261124-0159 PR-WS: メンバー行を削除した直後から、成立済みの本文購読にも届けない（F00 §20.5.5 失効契機 (3)）。
        // 発行元のトランザクションの中で発行し、コミット前後に世代を上げ、コミット後に既存購読を再認可させる
        applicationEventPublisher.publishEvent(
                new StompAccessInvalidatedEvent(java.util.Set.of(StompAccessKeys.channel(channelId))));
    }

    /**
     * チャンネルが削除されたことを通知する。
     *
     * @param channelId 対象チャンネルID
     */
    public void publishChannelDeleted(Long channelId) {
        send(channelId, ChatChannelEventPayload.channelDeleted());
    }

    /**
     * チャンネルがアーカイブされたことを通知する。
     *
     * @param channelId 対象チャンネルID
     */
    public void publishChannelArchived(Long channelId) {
        send(channelId, ChatChannelEventPayload.channelArchived());
    }

    /**
     * チャンネルのアーカイブが解除されたことを通知する。
     *
     * @param channelId 対象チャンネルID
     */
    public void publishChannelUnarchived(Long channelId) {
        send(channelId, ChatChannelEventPayload.channelUnarchived());
    }

    /** 未読の更新は本文通知と分け、成功commit後だけ再取得を促す。 */
    public void publishUnreadInvalidated(Long channelId, Long userId) {
        applicationEventPublisher.publishEvent(
                new com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent(channelId, userId));
    }

    private void send(Long channelId, ChatChannelEventPayload payload) {
        messagingTemplate.convertAndSend(String.format(DESTINATION_FORMAT, channelId), payload);
    }
}
