package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.event.ReliableEvent;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/** 支払成立と一緒に配信を保存し、監査はauthが所有する。 */
public record PaymentRequestPaidAuditEvent(Long payerUserId, Long organizationId, UUID advanceId,
                                          UUID escrowId, UUID paymentRequestId, LocalDateTime occurredAt)
        implements ReliableEvent {
    public PaymentRequestPaidAuditEvent {
        Objects.requireNonNull(advanceId);
        Objects.requireNonNull(escrowId);
        Objects.requireNonNull(paymentRequestId);
        // audit_logs の既存DATETIMEと同じ精度で、確定済み支払時刻を再配信にも使う。
        occurredAt = Objects.requireNonNull(occurredAt).withNano(0);
    }
}
