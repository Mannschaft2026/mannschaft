package com.mannschaft.app.schedule.event;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * チーム・組織の予定の中身が変わったことを表す確実配信イベント（送信 Webhook「予定の更新」の元。F09.9）。
 *
 * <p>1 回の更新操作につき 1 件。中身の変わらない保存と、対象者限定・管理者のみ・カスタム公開範囲の予定では発行しない。
 * 発行後に公開範囲が絞られることがあるため、受け手は送る直前に {@code ScheduleWebhookViewService} でもう一度確かめる。</p>
 *
 * <p>payload は保存・再投入されるため、ID と発生時刻だけを運ぶ。題名・氏名は載せない（受け手が送る直前に照会する）。
 * チームと組織のどちらの出来事かは、{@code teamId} / {@code organizationId} のうち値のある方で決まる。</p>
 *
 * @param eventId           出来事の識別子。発行時に固定し、再配信でも変えない（受け手の重複判別に使う）
 * @param scheduleId        更新された予定の ID（繰り返しの「すべて」は親の予定）
 * @param teamId            チームの出来事ならチーム ID、そうでなければ null
 * @param organizationId    組織の出来事なら組織 ID、そうでなければ null
 * @param occurredAtInstant 発生時刻
 */
public record ScheduleContentUpdatedReliableEvent(
        UUID eventId,
        Long scheduleId,
        Long teamId,
        Long organizationId,
        Instant occurredAtInstant) implements ReliableEvent {

    public ScheduleContentUpdatedReliableEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(occurredAtInstant, "occurredAtInstant");
        if ((teamId == null) == (organizationId == null)) {
            throw new IllegalArgumentException("teamId と organizationId はどちらか一方だけを指定してください");
        }
    }

    /** 新しい識別子を採番して作る（発行側が使う）。 */
    public static ScheduleContentUpdatedReliableEvent of(Long scheduleId, Long teamId, Long organizationId, Instant occurredAt) {
        return new ScheduleContentUpdatedReliableEvent(UuidV7.generate(), scheduleId, teamId, organizationId, occurredAt);
    }

    /** {@link com.mannschaft.app.common.event.DomainEvent} の壁時計契約。保存するのは UTC の瞬間。 */
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
