package com.mannschaft.app.webhook.event;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * 送信 Webhook の宛先が、最終失敗の連続で自動停止したことを表す確実配信イベント（F09.9）。
 *
 * <p>停止と同じトランザクションで発行し、停止の直後にサーバーが落ちても通知が失われないようにする。
 * payload は保存されるため ID と発生時刻だけを運び、宛先の名前や URL は載せない。</p>
 *
 * @param eventId           出来事の識別子。通知の重複防止にも使う
 * @param endpointId        停止した宛先の ID
 * @param teamId            チームの宛先ならチーム ID、そうでなければ null
 * @param organizationId    組織の宛先なら組織 ID、そうでなければ null
 * @param occurredAtInstant 停止した時刻
 */
public record WebhookEndpointAutoDisabledReliableEvent(
        UUID eventId,
        Long endpointId,
        Long teamId,
        Long organizationId,
        Instant occurredAtInstant) implements ReliableEvent {

    public WebhookEndpointAutoDisabledReliableEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(endpointId, "endpointId");
        Objects.requireNonNull(occurredAtInstant, "occurredAtInstant");
        if ((teamId == null) == (organizationId == null)) {
            throw new IllegalArgumentException("teamId と organizationId はどちらか一方だけを指定してください");
        }
    }

    /** 新しい識別子を採番して作る（発行側が使う）。 */
    public static WebhookEndpointAutoDisabledReliableEvent of(Long endpointId, Long teamId, Long organizationId,
                                                              Instant occurredAt) {
        return new WebhookEndpointAutoDisabledReliableEvent(UuidV7.generate(), endpointId, teamId, organizationId,
                occurredAt);
    }

    /** {@link com.mannschaft.app.common.event.DomainEvent} の壁時計契約。保存するのは UTC の瞬間。 */
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
