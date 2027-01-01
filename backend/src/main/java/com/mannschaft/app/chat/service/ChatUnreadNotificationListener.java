package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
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

    public ChatUnreadNotificationListener(ChatChannelMemberRepository memberRepository,
            ChatChannelAccessGuard accessGuard, SimpMessagingTemplate messagingTemplate,
            PlatformTransactionManager transactionManager, ChatMessagePublisher messagePublisher) {
        this.memberRepository = memberRepository;
        this.accessGuard = accessGuard;
        this.messagingTemplate = messagingTemplate;
        this.messagePublisher = messagePublisher;
        outsideTransaction = new TransactionTemplate(transactionManager);
        outsideTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    }

    /** rollbackした削除を表示へ反映させない。既存本文イベントも成功commit後に送る。 */
    @TransactionalEventListener
    public void onMessageDeleted(com.mannschaft.app.chat.event.ChatMessageDeletedEvent event) {
        outsideTransaction.executeWithoutResult(status -> messagePublisher.publishDeleted(
                event.channelId(), event.messageId(), event.deletedAt()));
    }

    /** 元のcommit済みTXを中断し、現在の参加・スコープ資格で一括再認可する。 */
    @TransactionalEventListener
    public void onUnreadInvalidated(ChatUnreadInvalidatedEvent event) {
        outsideTransaction.executeWithoutResult(status -> {
            var candidates = event.userId() == null ? memberRepository.findUserIdsByChannelId(event.channelId())
                    : java.util.List.of(event.userId());
            for (Long userId : accessGuard.filterStompViewers(event.channelId(), candidates)) {
                messagingTemplate.convertAndSendToUser(userId.toString(), "/queue/chat-unread", Map.of());
            }
        });
    }
}
