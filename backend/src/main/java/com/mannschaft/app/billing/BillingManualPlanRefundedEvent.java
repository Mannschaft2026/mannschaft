package com.mannschaft.app.billing;

import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/** 確定した返金操作の参照。通知先は配信時に変更記録から解決する。 */
public record BillingManualPlanRefundedEvent(UUID operationId, Long organizationId,
                                             Instant occurredAtInstant) implements ReliableEvent {
    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredAtInstant, UserZoneLocalDateTimeParser.SERVER_ZONE);
    }
}
