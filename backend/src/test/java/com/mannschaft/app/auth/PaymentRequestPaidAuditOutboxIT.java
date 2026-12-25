package com.mannschaft.app.auth;

import com.mannschaft.app.auth.service.AuditLogQueryService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.event.PaymentRequestPaidAuditEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentRequestPaidAuditOutboxIT extends AbstractMySqlIntegrationTest {
    private static final String EVENT_TYPE = PaymentRequestPaidAuditEvent.class.getName();

    @PersistenceContext private EntityManager entityManager;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private IncompleteEventPublications publications;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AuditLogQueryService auditQuery;

    private final UUID advanceId = UUID.randomUUID();
    private final UUID escrowId = UUID.randomUUID();
    private final UUID requestId = UUID.randomUUID();
    private final Instant paidAt = Instant.parse("2026-12-21T15:25:00.123Z");
    private final Instant persistedPaidAt = paidAt.truncatedTo(ChronoUnit.SECONDS);

    @Test
    void 支払取引をロールバックすると未配達行も監査行も残らない() {
        byte[] publicationId = transactions.execute(tx -> {
            byte[] id = publishAndFlush();
            assertThat(attemptCount(id)).isEqualTo(1);
            assertThat(auditCount()).isZero();
            tx.setRollbackOnly();
            return id;
        });

        assertThat(publicationCount()).isZero();
        assertThat(attemptCount(publicationId)).isZero();
        assertThat(auditCount()).isZero();
    }

    @Test
    void 監査書込み失敗を再配送し同じ立替の配信が重なっても監査は一行() {
        jdbc.execute("""
                CREATE TRIGGER cmp0852_payment_audit_failure
                BEFORE INSERT ON audit_logs FOR EACH ROW
                BEGIN
                    IF NEW.source_event_id = UUID_TO_BIN('%s') THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261215-0852 audit failure';
                    END IF;
                END
                """.formatted(advanceId));
        byte[] failedPublicationId;
        try {
            failedPublicationId = publishCommitted();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(pendingFailureCount()).isEqualTo(1);
                assertThat(auditCount()).isZero();
            });
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS cmp0852_payment_audit_failure");
        }

        // 本番の5分経過条件を待たずに満たすため、この試行の発行時刻だけを戻す。
        assertThat(jdbc.update("""
                UPDATE event_publication
                SET publication_date = UTC_TIMESTAMP() - INTERVAL 10 MINUTE
                WHERE id = ?
                """, failedPublicationId)).isEqualTo(1);
        publications.resubmitIncompletePublicationsOlderThan(Duration.ofMinutes(5));
        assertDeliveryRemoved(failedPublicationId);

        byte[] repeatedPublicationId = publishCommitted();
        assertDeliveryRemoved(repeatedPublicationId);
        assertThat(jdbc.queryForObject("SELECT user_id FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString())).isEqualTo(51L);
        assertThat(jdbc.queryForObject("SELECT organization_id FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString())).isEqualTo(52L);
        assertThat(jdbc.queryForObject("SELECT created_at FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                LocalDateTime.class, advanceId.toString()))
                .isEqualTo(LocalDateTime.ofInstant(persistedPaidAt, ZoneOffset.UTC));
        long id = jdbc.queryForObject("SELECT id FROM audit_logs WHERE source_event_id = UUID_TO_BIN(?)",
                Long.class, advanceId.toString());
        var response = auditQuery.getMyLogs(51L, null, null, null, null, null, 5).getData().stream()
                .filter(row -> row.getId().equals(id)).findFirst().orElseThrow();
        assertThat(response.getCreatedAt())
                .isEqualTo(LocalDateTime.ofInstant(persistedPaidAt, UserZoneLocalDateTimeParser.SERVER_ZONE));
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

    private byte[] publishCommitted() {
        return transactions.execute(tx -> publishAndFlush());
    }

    private byte[] publishAndFlush() {
        events.publishEvent(event());
        entityManager.flush();
        return jdbc.queryForObject("""
                SELECT id FROM event_publication WHERE event_type = ? AND serialized_event LIKE ?
                """, byte[].class, EVENT_TYPE, payloadMatch());
    }

    private Long attemptCount(byte[] publicationId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM event_publication_attempts WHERE publication_id = ?",
                Long.class, publicationId);
    }

    private void assertDeliveryRemoved(byte[] publicationId) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(publicationCount()).isZero();
            assertThat(attemptCount(publicationId)).isZero();
            assertThat(auditCount()).isEqualTo(1);
        });
    }

    private Long pendingFailureCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM event_publication p
                JOIN event_publication_attempts a ON a.publication_id = p.id
                WHERE p.event_type = ? AND p.serialized_event LIKE ? AND a.status = 'PENDING' AND a.failure_code = 'LISTENER_FAILURE'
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
