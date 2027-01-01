package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;

/** 確定済み未読変更を、現在も閲覧できる参加者のユーザー専用queueへ通知する。 */
@Component
public class ChatUnreadNotificationListener {
    private final ChatChannelMemberRepository memberRepository;
    private final ChatChannelAccessGuard accessGuard;
    private final SimpMessagingTemplate messagingTemplate;
    private final TransactionTemplate outsideTransaction;
    private final ChatMessagePublisher messagePublisher;
    private final ChatUnreadLocalDelivery localDelivery;

    public ChatUnreadNotificationListener(ChatChannelMemberRepository memberRepository,
            ChatChannelAccessGuard accessGuard, SimpMessagingTemplate messagingTemplate,
            PlatformTransactionManager transactionManager, ChatMessagePublisher messagePublisher,
            ChatUnreadLocalDelivery localDelivery) {
        this.memberRepository = memberRepository;
        this.accessGuard = accessGuard;
        this.messagingTemplate = messagingTemplate;
        this.messagePublisher = messagePublisher;
        this.localDelivery = localDelivery;
        outsideTransaction = new TransactionTemplate(transactionManager);
        outsideTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    /** rollbackした削除を表示へ反映させない。既存本文イベントも成功commit後に送る。 */
    @org.springframework.scheduling.annotation.Async("event-pool")
    @TransactionalEventListener
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "削除成功commit後の本文イベント配送。対応するgate_keyと個別停止手段がなく、削除確定を表示へ反映するため常時実行する")
    public void onMessageDeleted(com.mannschaft.app.chat.event.ChatMessageDeletedEvent event) {
        outsideTransaction.executeWithoutResult(status -> messagePublisher.publishDeleted(
                event.channelId(), event.messageId(), event.deletedAt()));
    }

    /** 元のcommit済みTXを中断し、現在の参加・スコープ資格で一括再認可する。 */
    @org.springframework.scheduling.annotation.Async("event-pool")
    @TransactionalEventListener
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "投稿・削除・既読の成功commit後の未読再取得通知。対応するgate_keyと個別停止手段がなく、表示の収束に必要なため常時実行する")
    public void onUnreadInvalidated(ChatUnreadInvalidatedEvent event) {
        outsideTransaction.executeWithoutResult(status -> {
            if (event.userId() != null) {
                // 個人の既読は本人にだけ送る。操作のタイミングをchannel全体へ中継しない。
                if (memberRepository.existsByChannelIdAndUserId(event.channelId(), event.userId())) {
                    for (Long userId : accessGuard.filterStompViewers(event.channelId(), java.util.List.of(event.userId()))) {
                        messagingTemplate.convertAndSendToUser(userId.toString(), "/queue/chat-unread", Map.of());
                    }
                }
                return;
            }
            // clientは購読できない内部宛先。既存BROADCAST relayで定数サイズのchannelIdだけを全ノードへ運ぶ。
            messagingTemplate.convertAndSend(
                    com.mannschaft.app.websocket.relay.WebSocketRelayConstants.CHAT_UNREAD_INTENT, event.channelId());
            localDelivery.deliver(event.channelId());
        });
    }
}
