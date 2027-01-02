package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatUnreadNotificationListenerTest {
    @Mock ChatChannelMemberRepository members;
    @Mock ChatChannelAccessGuard guard;
    @Mock SimpMessagingTemplate messaging;
    @Mock PlatformTransactionManager transactions;
    @Mock ChatMessagePublisher publisher;
    @Mock ChatUnreadLocalDelivery localDelivery;

    @Test
    void 既読操作は本人だけへ通知し全ノードの未読intentを送らない() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(members.existsByChannelIdAndUserId(7L, 42L)).thenReturn(true);
        when(guard.filterStompViewers(7L, List.of(42L))).thenReturn(java.util.Set.of(42L));
        var listener = new ChatUnreadNotificationListener(members, guard, messaging, transactions, publisher, localDelivery);

        listener.onUnreadInvalidated(new ChatUnreadInvalidatedEvent(7L, 42L));

        verify(messaging).convertAndSendToUser("42", "/queue/chat-unread", Map.of());
        verifyNoMoreInteractions(messaging);
        verifyNoInteractions(localDelivery, publisher);
    }

    @Test
    void 既読操作後に参加資格を失った本人へ通知しない() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(members.existsByChannelIdAndUserId(7L, 42L)).thenReturn(false);
        var listener = new ChatUnreadNotificationListener(members, guard, messaging, transactions, publisher, localDelivery);

        listener.onUnreadInvalidated(new ChatUnreadInvalidatedEvent(7L, 42L));

        verifyNoInteractions(messaging, guard, localDelivery, publisher);
    }
}
