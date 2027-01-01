package com.mannschaft.app.event.event;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * イベントが公開（DRAFT から PUBLISHED）されたことを表す確実配信イベント（送信 Webhook「イベントの公開」の元。F09.9）。
 *
 * <p>作成時は下書きなので発行しない。公開範囲による「送ってよいか」は発行時に判定せず、受け手が送る直前に
 * {@code EventWebhookViewService} で確かめる。</p>
 *
 * <p>payload は保存・再投入されるため、ID と発生時刻だけを運ぶ。題名・氏名は載せない（受け手が送る直前に照会する）。
 * チームと組織のどちらの出来事かは、{@code teamId} / {@code organizationId} のうち値のある方で決まる。</p>
 *
 * @param eventId           出来事の識別子。発行時に固定し、再配信でも変えない（受け手の重複判別に使う）
 * @param publishedEventId  公開されたイベント（events）の ID
 * @param teamId            チームの出来事ならチーム ID、そうでなければ null
 * @param organizationId    組織の出来事なら組織 ID、そうでなければ null
 * @param occurredAtInstant 発生時刻
 */
public record EventPublishedReliableEvent(
        UUID eventId,
        Long publishedEventId,
        Long teamId,
        Long organizationId,
        Instant occurredAtInstant) implements ReliableEvent {

    public EventPublishedReliableEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(publishedEventId, "publishedEventId");
        Objects.requireNonNull(occurredAtInstant, "occurredAtInstant");
        if ((teamId == null) == (organizationId == null)) {
            throw new IllegalArgumentException("teamId と organizationId はどちらか一方だけを指定してください");
        }
    }

    /** 新しい識別子を採番して作る（発行側が使う）。 */
    public static EventPublishedReliableEvent of(Long publishedEventId, Long teamId, Long organizationId, Instant occurredAt) {
        return new EventPublishedReliableEvent(UuidV7.generate(), publishedEventId, teamId, organizationId, occurredAt);
    }

    /** {@link com.mannschaft.app.common.event.DomainEvent} の壁時計契約。保存するのは UTC の瞬間。 */
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
