package com.mannschaft.app.event.repository;

import java.time.LocalDateTime;

/**
 * {@link EventRepository#findMyOrganizingUndismissedExpiredEvents} の投影インターフェース。
 *
 * <p>Spring Data JPA の Interface-based Projection。
 * {@code subtitle} が NULL のときの fallback (slug) は Service 層で組み立てる。</p>
 */
public interface DismissalReminderTargetProjection {
    Long getEventId();

    String getSubtitle();

    String getSlug();

    Long getTeamId();

    String getTeamName();

    LocalDateTime getEndAt();

    Byte getReminderCount();
}
