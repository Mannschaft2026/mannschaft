package com.mannschaft.app.auth.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.payment.event.PaymentRequestPaidAuditEvent;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 支払ドメインで確定した配信をauthの独立トランザクションへ渡す。 */
@Component
@RequiredArgsConstructor
public class PaymentRequestPaidAuditListener {
    private final AuditLogService auditLogs;
    private final ObjectMapper mapper;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "成立済みの請求支払を監査に反映し、未完了の配信を再試行するため")
    @ModuleEventListener(id = "auth.payment-request-paid-audit")
    public void record(PaymentRequestPaidAuditEvent event) throws JsonProcessingException {
        String metadata = mapper.writeValueAsString(Map.of(
                "advanceId", event.advanceId().toString(),
                "escrowId", event.escrowId().toString(),
                "paymentRequestId", event.paymentRequestId().toString()));
        auditLogs.recordPaymentRequestPaidOnce(event.advanceId(), event.payerUserId(), event.organizationId(),
                metadata, event.occurredAtInstant());
    }
}
