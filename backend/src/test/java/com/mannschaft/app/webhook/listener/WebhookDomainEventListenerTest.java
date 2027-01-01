package com.mannschaft.app.webhook.listener;

import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.webhook.WebhookEventType;
import com.mannschaft.app.webhook.service.WebhookDeliveryEnqueueService;
import com.mannschaft.app.webhook.service.WebhookDeliveryGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("送信 Webhook の出来事の受け取り")
class WebhookDomainEventListenerTest {

    private static final MemberJoinedReliableEvent JOINED = new MemberJoinedReliableEvent(
            UUID.randomUUID(), 1L, 2L, null, Instant.parse("2026-12-26T00:00:00Z"));

    @Mock
    private WebhookDeliveryEnqueueService enqueueService;

    @Mock
    private WebhookDeliveryGate gate;

    @InjectMocks
    private WebhookDomainEventListener listener;

    @Test
    @DisplayName("発行時の event_id と時刻のまま記録を頼む")
    void 記録を頼む() {
        listener.onMemberJoined(JOINED);
        verify(enqueueService).enqueue(WebhookEventType.MEMBER_JOINED, 2L, null, JOINED.eventId(),
                JOINED.occurredAtInstant(), null);
    }

    @Test
    @DisplayName("機能が閉じていれば何もしない")
    void 閉鎖中は記録しない() {
        when(gate.isClosed()).thenReturn(true);
        listener.onMemberJoined(JOINED);
        verifyNoInteractions(enqueueService);
    }

    @Test
    @DisplayName("記録の失敗は握りつぶさず投げる（確実配信に再投入させる）")
    void 失敗は投げる() {
        IllegalStateException failure = new IllegalStateException("DB に書けない");
        doThrow(failure).when(enqueueService).enqueue(any(), any(), any(), any(), any(), any());
        assertThatThrownBy(() -> listener.onMemberJoined(JOINED)).isSameAs(failure);
    }

    @Test
    @DisplayName("リスナーの id は固定（変えると、配信待ちのイベントの届け先が失われる）")
    void idは固定() {
        assertThat(Arrays.stream(WebhookDomainEventListener.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(ModuleEventListener.class))
                .map(method -> method.getAnnotation(ModuleEventListener.class).id()))
                .containsExactlyInAnyOrder("webhook.member-joined", "webhook.member-left",
                        "webhook.event-published", "webhook.schedule-content-updated");
    }
}
