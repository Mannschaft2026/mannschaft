package com.mannschaft.app.chat.service;

import com.mannschaft.app.websocket.relay.WebSocketRelayConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** ノード内の未読queue実購読者だけを現在認可し、本文を含まない再取得通知を送る。 */
@Component
@RequiredArgsConstructor
public class ChatUnreadLocalDelivery {
    public static final String SUBSCRIPTION = "/user/queue/chat-unread";
    private final SimpUserRegistry userRegistry;
    private final ChatChannelAccessGuard accessGuard;
    private final SimpMessagingTemplate messagingTemplate;

    /** 全参加者を走査しない。購読者0のノードではDBを読まない。 */
    public void deliver(long channelId) {
        Set<Long> candidates = new HashSet<>();
        for (var user : userRegistry.getUsers()) {
            boolean subscribed = user.getSessions().stream().flatMap(session -> session.getSubscriptions().stream())
                    .anyMatch(subscription -> SUBSCRIPTION.equals(subscription.getDestination()));
            if (!subscribed) continue;
            try {
                Long userId = Long.valueOf(user.getName());
                if (userId > 0) candidates.add(userId);
            } catch (NumberFormatException nonUserPrincipal) {
                // 掲示端末など数値userIdを持たないPrincipalは個人の未読を購読しない。
                continue;
            }
        }
        if (candidates.isEmpty()) return;
        for (Long userId : accessGuard.filterUnreadQueueViewers(channelId, candidates)) {
            // 全ノードは同じintentを受ける。ここからUSER relayへ再publishすると重複するため既存マーカーを使う。
            SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
            headers.setHeader(WebSocketRelayConstants.RELAY_MARKER_HEADER, Boolean.TRUE);
            headers.setLeaveMutable(true);
            messagingTemplate.convertAndSendToUser(userId.toString(), "/queue/chat-unread", Map.of(), headers.getMessageHeaders());
        }
    }
}
