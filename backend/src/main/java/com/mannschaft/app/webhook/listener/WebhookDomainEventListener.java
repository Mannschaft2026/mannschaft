package com.mannschaft.app.webhook.listener;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.event.event.EventPublishedReliableEvent;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.membership.event.MemberLeftReliableEvent;
import com.mannschaft.app.schedule.event.ScheduleContentUpdatedReliableEvent;
import com.mannschaft.app.webhook.WebhookEventType;
import com.mannschaft.app.webhook.service.WebhookDeliveryEnqueueService;
import com.mannschaft.app.webhook.service.WebhookDeliveryGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * 参加・退出・イベントの公開・予定の更新を受けて、送信 Webhook の配信記録を作る（F09.9）。
 *
 * <p>ここでは送信しない。記録の失敗は握りつぶさず投げる（投げないと配信済みとみなされ、出来事が失われる）。
 * 機能が閉じている間の出来事は記録しない。再開したときに古い出来事を一斉に送らないため。</p>
 */
@Component
@RequiredArgsConstructor
public class WebhookDomainEventListener {

    private final WebhookDeliveryEnqueueService enqueueService;
    private final WebhookDeliveryGate gate;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "閉鎖中かどうかは本体で判定し、閉鎖中の出来事は記録せずに受け取り済みにするため")
    @ModuleEventListener(id = "webhook.member-joined")
    public void onMemberJoined(MemberJoinedReliableEvent event) {
        record(WebhookEventType.MEMBER_JOINED, event.teamId(), event.organizationId(), event.eventId(),
                event.occurredAtInstant(), null);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "閉鎖中かどうかは本体で判定し、閉鎖中の出来事は記録せずに受け取り済みにするため")
    @ModuleEventListener(id = "webhook.member-left")
    public void onMemberLeft(MemberLeftReliableEvent event) {
        record(WebhookEventType.MEMBER_LEFT, event.teamId(), event.organizationId(), event.eventId(),
                event.occurredAtInstant(), null);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "閉鎖中かどうかは本体で判定し、閉鎖中の出来事は記録せずに受け取り済みにするため")
    @ModuleEventListener(id = "webhook.event-published")
    public void onEventPublished(EventPublishedReliableEvent event) {
        record(WebhookEventType.EVENT_CREATED, event.teamId(), event.organizationId(), event.eventId(),
                event.occurredAtInstant(), event.publishedEventId());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "閉鎖中かどうかは本体で判定し、閉鎖中の出来事は記録せずに受け取り済みにするため")
    @ModuleEventListener(id = "webhook.schedule-content-updated")
    public void onScheduleContentUpdated(ScheduleContentUpdatedReliableEvent event) {
        record(WebhookEventType.SCHEDULE_UPDATED, event.teamId(), event.organizationId(), event.eventId(),
                event.occurredAtInstant(), event.scheduleId());
    }

    private void record(WebhookEventType type, Long teamId, Long organizationId, UUID eventId, Instant occurredAt,
                        Long subjectId) {
        if (gate.isClosed()) {
            return;
        }
        enqueueService.enqueue(type, teamId, organizationId, eventId, occurredAt, subjectId);
    }
}
