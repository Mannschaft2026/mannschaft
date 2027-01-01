package com.mannschaft.app.membership.event;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * 正式メンバーが新しく参加したことを表す確実配信イベント（送信 Webhook「参加」の元。F09.9）。
 *
 * <p>発行元は {@code MembershipService#join} だけ。サポーターの登録、役割変更に伴う在籍の付け替え、在籍行の補填では発行しない
 * （{@code MembershipJoinCause}）。</p>
 *
 * <p>payload は保存・再投入されるため、ID と発生時刻だけを運ぶ。題名・氏名は載せない（受け手が送る直前に照会する）。
 * チームと組織のどちらの出来事かは、{@code teamId} / {@code organizationId} のうち値のある方で決まる。</p>
 *
 * @param eventId           出来事の識別子。発行時に固定し、再配信でも変えない（受け手の重複判別に使う）
 * @param membershipId      参加した在籍行の ID
 * @param teamId            チームの出来事ならチーム ID、そうでなければ null
 * @param organizationId    組織の出来事なら組織 ID、そうでなければ null
 * @param occurredAtInstant 発生時刻
 */
public record MemberJoinedReliableEvent(
        UUID eventId,
        Long membershipId,
        Long teamId,
        Long organizationId,
        Instant occurredAtInstant) implements ReliableEvent {

    public MemberJoinedReliableEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(membershipId, "membershipId");
        Objects.requireNonNull(occurredAtInstant, "occurredAtInstant");
        if ((teamId == null) == (organizationId == null)) {
            throw new IllegalArgumentException("teamId と organizationId はどちらか一方だけを指定してください");
        }
    }

    /** 新しい識別子を採番して作る（発行側が使う）。 */
    public static MemberJoinedReliableEvent of(Long membershipId, Long teamId, Long organizationId, Instant occurredAt) {
        return new MemberJoinedReliableEvent(UuidV7.generate(), membershipId, teamId, organizationId, occurredAt);
    }

    /** {@link com.mannschaft.app.common.event.DomainEvent} の壁時計契約。保存するのは UTC の瞬間。 */
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
