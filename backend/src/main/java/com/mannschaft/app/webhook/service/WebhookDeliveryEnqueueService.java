package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.webhook.WebhookEventType;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 出来事を、購読している宛先ごとの送信待ち（配信ログの PENDING）として記録する（F09.9）。
 *
 * <p>送信はしない。失敗は例外のまま返し、確実配信の再投入に任せる。同じ {@code eventId} を何度受けても、
 * 宛先ごとに1件しか記録されない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookDeliveryEnqueueService {

    private final WebhookEndpointRepository endpointRepository;
    private final WebhookSubjectResolver subjectResolver;
    private final NameResolverService nameResolverService;
    private final WebhookPayloadFactory payloadFactory;
    private final WebhookDeliveryStore store;
    private final WebhookDeliveryDispatcher dispatcher;
    private final Clock clock;

    /**
     * 出来事を記録し、送信を起こす。
     *
     * @param teamId         チームの出来事ならチーム ID、そうでなければ null
     * @param organizationId 組織の出来事なら組織 ID、そうでなければ null
     * @param eventId        出来事の識別子（発行時に固定されたもの）
     * @param subjectId      イベント・予定の ID。参加・退出では null
     */
    public void enqueue(WebhookEventType type, Long teamId, Long organizationId, UUID eventId, Instant occurredAt,
                        Long subjectId) {
        String scopeType = teamId != null ? "TEAM" : "ORGANIZATION";
        Long scopeId = teamId != null ? teamId : organizationId;
        String eventType = type.keyFor(scopeType);

        List<Long> endpointIds = endpointRepository.findDeliveryTargets(scopeType, scopeId, eventType).stream()
                .map(WebhookEndpointEntity::getId)
                .toList();
        if (endpointIds.isEmpty()) {
            return;
        }
        Optional<WebhookSubjectResolver.Subject> subject = subjectResolver.resolve(type, scopeType, scopeId, subjectId);
        String slug = nameResolverService.resolveScopeSlug(scopeType, scopeId);
        if (subject.isEmpty() || slug == null) {
            log.info("Webhook を記録しない（送ってはいけない対象、または削除済みの scope）: eventId={}, eventType={}",
                    eventId, eventType);
            return;
        }
        String payload = payloadFactory.create(type, scopeType, nameResolverService.resolveScopeName(scopeType, scopeId),
                slug, eventId, occurredAt, subjectId, subject.get().title());
        store.insertPending(endpointIds, eventType, eventId, payload, Instant.now(clock));
        dispatcher.wakeUp();
    }
}
