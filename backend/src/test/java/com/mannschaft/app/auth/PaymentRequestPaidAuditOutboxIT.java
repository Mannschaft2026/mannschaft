package com.mannschaft.app.auth;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.payment.event.PaymentRequestPaidAuditEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentRequestPaidAuditOutboxIT extends AbstractMySqlIntegrationTest {
    private static final String EVENT_TYPE = PaymentRequestPaidAuditEvent.class.getName();

    @Autowired private ApplicationEventPublisher events;
    @Autowired private IncompleteEventPublications publications;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private AuditLogService auditLogs;

    private final UUID advanceId = UUID.randomUUID();
    private final UUID escrowId = UUID.randomUUID();
    private final UUID requestId = UUID.randomUUID();
    private final LocalDateTime paidAt = LocalDateTime.now().withNano(0);

    @Test
    void 支払取引をロールバックすると未配達行も監査行も残らない() {
        transactions.executeWithoutResult(tx -> {
            events.publishEvent(event());
            assertThat(publicationCount()).isEqualTo(1);
            assertThat(auditCount()).isZero();
            tx.setRollbackOnly();
        });

        assertThat(publicationCount()).isZero();
        assertThat(auditCount()).isZero();
    }

    @Test
    void 監査書込み失敗を再配送し同じ立替の配信が重なっても監査は一行() {
        doThrow(new IllegalStateException("監査DB書込み失敗を注入")).doCallRealMethod()
                .when(auditLogs).recordPaymentRequestPaidOnce(eq(advanceId), eq(51L), eq(52L), any(), eq(paidAt));

        transactions.executeWithoutResult(tx -> events.publishEvent(event()));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(pendingCount()).isEqualTo(1);
            assertThat(auditCount()).isZero();
        });

        publications.resubmitIncompletePublicationsOlderThan(Duration.ZERO);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(completedCount()).isEqualTo(1);
            assertThat(auditCount()).isEqualTo(1);
        });

        transactions.executeWithoutResult(tx -> events.publishEvent(event()));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(completedCount()).isEqualTo(2);
            assertThat(auditCount()).isEqualTo(1);
        });
        assertThat(jdbc.queryForObject("SELECT user_id FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString())).isEqualTo(51L);
        assertThat(jdbc.queryForObject("SELECT organization_id FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString())).isEqualTo(52L);
        assertThat(jdbc.queryForObject("SELECT created_at FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                LocalDateTime.class, advanceId.toString())).isEqualTo(paidAt);
        assertThat(jdbc.queryForObject("SELECT metadata FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                String.class, advanceId.toString())).contains("advanceId", advanceId.toString(), "escrowId", escrowId.toString(),
                        "paymentRequestId", requestId.toString());
    }

    private PaymentRequestPaidAuditEvent event() {
        return new PaymentRequestPaidAuditEvent(51L, 52L, advanceId, escrowId, requestId, paidAt);
    }

    private String payloadMatch() { return "%" + advanceId + "%"; }

    private Long publicationCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM event_publication WHERE event_type = ? AND serialized_event LIKE ?",
                Long.class, EVENT_TYPE, payloadMatch());
    }

    private Long completedCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM event_publication
                WHERE event_type = ? AND serialized_event LIKE ? AND completion_date IS NOT NULL
                """, Long.class, EVENT_TYPE, payloadMatch());
    }

    private Long pendingCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM event_publication p
                JOIN event_publication_attempts a ON a.publication_id = p.id
                WHERE p.event_type = ? AND p.serialized_event LIKE ? AND a.status = 'PENDING'
                """, Long.class, EVENT_TYPE, payloadMatch());
    }

    private Long auditCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString());
    }

    @AfterEach
    void cleanup() {
        transactions.executeWithoutResult(tx -> {
            jdbc.update("""
                    DELETE a FROM event_publication_attempts a JOIN event_publication p ON p.id = a.publication_id
                    WHERE p.event_type = ? AND p.serialized_event LIKE ?
                    """, EVENT_TYPE, payloadMatch());
            jdbc.update("DELETE FROM event_publication WHERE event_type = ? AND serialized_event LIKE ?", EVENT_TYPE, payloadMatch());
            jdbc.update("DELETE FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)", advanceId.toString());
        });
    }
}
