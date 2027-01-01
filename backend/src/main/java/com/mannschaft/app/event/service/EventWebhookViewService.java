package com.mannschaft.app.event.service;

import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.dto.EventWebhookView;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.schedule.dto.ScheduleWebhookView;
import com.mannschaft.app.schedule.service.ScheduleWebhookViewService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * イベントを外部（送信 Webhook）へ知らせるための照会窓口（F09.9）。
 *
 * <p>「外部へ送ってよいか」はこのドメインが決め、呼び出し側に判定を持たせない。発行から送信までに公開範囲が絞られることが
 * あるので、呼び出し側は送る直前に呼ぶこと。閲覧者を取らない内部窓口なので、Controller から利用者への応答に使ってはならない。</p>
 *
 * <p>紐づく予定の制限は schedule ドメインの窓口へ聞く。トランザクションをドメインの外へ広げないため、このクラスでは
 * トランザクションを開始しない（イベント・予定をそれぞれ主キーで 1 回ずつ読むだけ）。</p>
 */
@Service
@RequiredArgsConstructor
public class EventWebhookViewService {

    private final EventRepository eventRepository;
    private final ScheduleWebhookViewService scheduleWebhookViewService;

    /** 現在の状態で照会する。削除済み・存在しないイベントは空。 */
    public Optional<EventWebhookView> findView(Long eventId) {
        return eventRepository.findById(eventId).map(this::toView);
    }

    private EventWebhookView toView(EventEntity event) {
        boolean deliverable = event.getStatus() != EventStatus.DRAFT
                && isVisibleBelowAdmin(event.getVisibility())
                && isLinkedScheduleDeliverable(event.getScheduleId());
        boolean team = event.getScopeType() == EventScopeType.TEAM;
        return new EventWebhookView(event.getId(), team ? event.getScopeId() : null, team ? null : event.getScopeId(),
                event.getScheduleId(), event.getVisibility().name(), deliverable, deliverable ? titleOf(event) : null);
    }

    /** 管理者限定でないか。値が増えたときに判断を迫るため、default を置かず網羅する。 */
    private static boolean isVisibleBelowAdmin(EventVisibility visibility) {
        return switch (visibility) {
            case PUBLIC, SUPPORTERS_AND_ABOVE, MEMBERS_ONLY, MEMBERS_AND_ABOVE, SCOPE_AFFILIATED -> true;
            case ADMINS_AND_ABOVE -> false;
        };
    }

    /** 紐づく予定が送ってよいものか。予定が削除済みなどで制限を確かめられないときは送らない側に倒す。 */
    private boolean isLinkedScheduleDeliverable(Long scheduleId) {
        return scheduleId == null
                || scheduleWebhookViewService.findView(scheduleId).map(ScheduleWebhookView::deliverable).orElse(false);
    }

    private static String titleOf(EventEntity event) {
        String subtitle = event.getSubtitle();
        return subtitle != null && !subtitle.isBlank() ? subtitle : event.getSlug();
    }
}
