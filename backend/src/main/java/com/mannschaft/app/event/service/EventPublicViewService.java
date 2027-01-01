package com.mannschaft.app.event.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.event.dto.EventPublicView;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

/**
 * 公開ページ（F19.1）へ公開イベントを渡す照会窓口。
 *
 * <p>公開範囲が PUBLIC で、公開してよい状態のイベントだけを返す（条件は {@link EventRepository} の公開用の検索が持つ）。
 * スコープ自体が公開されているか・イベント公開の設定が有効かは、呼び出し側が先に確かめること。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class EventPublicViewService {

    private final EventRepository eventRepository;

    /** チームの公開イベントを新しい順に返す。 */
    public Page<EventPublicView> findByTeam(Long teamId, Pageable pageable) {
        return eventRepository.findPublicByTeamId(teamId, pageable).map(EventPublicViewService::toView);
    }

    /** 組織の公開イベントを新しい順に返す。 */
    public Page<EventPublicView> findByOrganization(Long organizationId, Pageable pageable) {
        return eventRepository.findPublicByOrganizationId(organizationId, pageable).map(EventPublicViewService::toView);
    }

    private static EventPublicView toView(EventEntity event) {
        return new EventPublicView(event.getId(), event.getSlug(), event.displayTitle(), event.getSubtitle(),
                event.getSummary(), event.getStatus() != null ? event.getStatus().name() : null,
                event.getVenueName(), event.getVenueAddress(), event.getMaxCapacity(), event.getRegistrationCount(),
                event.getScheduleId(), toOffsetDateTime(event.getCreatedAt()));
    }

    /** サーバー保持形式（{@code SERVER_ZONE} の壁時計）を、時差つきの日時へ変換する。 */
    private static OffsetDateTime toOffsetDateTime(LocalDateTime value) {
        return value == null ? null : value.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime();
    }
}
