package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.event.service.EventWebhookViewService;
import com.mannschaft.app.schedule.service.ScheduleWebhookViewService;
import com.mannschaft.app.webhook.WebhookEventType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

/**
 * 出来事の対象（イベント・予定）を、いまの状態で外部へ送ってよいか確かめる（F09.9）。
 *
 * <p>送ってよいかの判断は各ドメインの照会 Service が持つ。公開範囲は記録の後にも絞られるので、記録するときだけでなく、
 * 初回・自動再送・手動再送のどれでも送る直前に毎回確かめる。</p>
 */
@Component
@RequiredArgsConstructor
public class WebhookSubjectResolver {

    private final EventWebhookViewService eventViewService;
    private final ScheduleWebhookViewService scheduleViewService;
    private final WebhookPayloadFactory payloadFactory;
    private final NameResolverService nameResolverService;

    /**
     * 送ってよい対象。
     *
     * @param title 題名。題名の無い種別（参加・退出）では null
     */
    public record Subject(String title) {
    }

    /** 送ってよければ対象を返す。送ってはいけない・存在しない・scope が違うときは空。 */
    public Optional<Subject> resolve(WebhookEventType type, String scopeType, Long scopeId, Long subjectId) {
        return switch (type) {
            case MEMBER_JOINED, MEMBER_LEFT -> Optional.of(new Subject(null));
            case EVENT_CREATED -> eventViewService.findView(subjectId)
                    .filter(view -> view.deliverable()
                            && sameScope(scopeType, scopeId, view.teamId(), view.organizationId()))
                    .map(view -> new Subject(view.title()));
            case SCHEDULE_UPDATED -> scheduleViewService.findView(subjectId)
                    .filter(view -> view.deliverable()
                            && sameScope(scopeType, scopeId, view.teamId(), view.organizationId()))
                    .map(view -> new Subject(view.title()));
        };
    }

    /**
     * 記録済みの配信を、いま送ってよいか。チーム・組織が削除されていれば、どの種別も送らない（本文に名前が入っているため）。
     * 種別や対象を読み取れないときは送らない側に倒す。
     */
    public boolean isStillDeliverable(ClaimedWebhookDelivery delivery) {
        // 論理削除された scope の slug は引けない。キャッシュを通らないので、削除の直後から効く
        if (nameResolverService.resolveScopeSlug(delivery.scopeType(), delivery.scopeId()) == null) {
            return false;
        }
        Optional<WebhookEventType> type = WebhookEventType.fromKey(delivery.scopeType(), delivery.eventType());
        if (type.isEmpty()) {
            return false;
        }
        return switch (type.get()) {
            case MEMBER_JOINED, MEMBER_LEFT -> true;
            case EVENT_CREATED, SCHEDULE_UPDATED -> payloadFactory.subjectIdOf(type.get(), delivery.payload())
                    .flatMap(id -> resolve(type.get(), delivery.scopeType(), delivery.scopeId(), id))
                    .isPresent();
        };
    }

    private static boolean sameScope(String scopeType, Long scopeId, Long teamId, Long organizationId) {
        return Objects.equals(scopeId, "TEAM".equals(scopeType) ? teamId : organizationId);
    }
}
