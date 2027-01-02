package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.config.jackson.LocalDateTimeTimezoneDeserializer;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261230-1648 試練 AC-9: 30日パージバッチ {@link EmailOutboxPayloadPurgeBatch#purge()} の境界と全件処理。
 *
 * <ul>
 *   <li>{@code created_at} がちょうど30日前の行は payload を残し、30日を1秒でも過ぎた行は payload を NULL にする</li>
 *   <li>1 回の区切り件数（{@link EmailOutboxPayloadPurgeBatch#BATCH_SIZE}）を超える行数でも、1 回の {@code purge()} で全件処理する</li>
 *   <li>payload 以外（状態）は変えない</li>
 * </ul>
 *
 * <h2>時刻</h2>
 * <p>outbox の既存の流儀（{@code @Qualifier("wallClock") Clock clock} フィールド）に合わせ、実 Bean の {@code clock} を
 * 固定時計へ一時的に差し替えて基準時刻を決める（{@link AfterEach} で戻す）。固定時刻は実時刻（秒切り捨て）にし、
 * 他テストの新しい行を巻き込まない。{@code created_at} の書き込みはバッチの閾値と同じ Hibernate の束縛経路
 * （native UPDATE に {@link LocalDateTime} を渡す）で行い、格納基準の換算を両者で揃える。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261230-1648 AC-9: 30日パージバッチの境界と全件処理")
class EmailOutboxPayloadPurgeBatchIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private EmailOutboxPayloadPurgeBatch purgeBatch;
    @Autowired
    private EmailOutboxService emailOutboxService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @PersistenceContext
    private EntityManager entityManager;

    private Object batchTarget;
    private Object originalClock;
    private LocalDateTime now;
    private String sourceDomain;

    @BeforeEach
    void setUp() {
        sourceDomain = "t1648-" + UUID.randomUUID().toString().substring(0, 8);
        now = LocalDateTime.now(LocalDateTimeTimezoneDeserializer.SERVER_ZONE).truncatedTo(ChronoUnit.SECONDS);
        Clock fixed = Clock.fixed(now.atZone(LocalDateTimeTimezoneDeserializer.SERVER_ZONE).toInstant(),
                LocalDateTimeTimezoneDeserializer.SERVER_ZONE);
        batchTarget = AopTestUtils.getUltimateTargetObject(purgeBatch);
        originalClock = ReflectionTestUtils.getField(batchTarget, "clock");
        ReflectionTestUtils.setField(batchTarget, "clock", fixed);
    }

    @AfterEach
    void restore() {
        if (batchTarget != null) {
            ReflectionTestUtils.setField(batchTarget, "clock", originalClock);
        }
        jdbcTemplate.update("DELETE FROM email_outbox WHERE source_domain = ?", sourceDomain);
    }

    @Test
    @DisplayName("ちょうど30日前の行は残し、30日+1秒前の行は payload を NULL にする（状態は変えない）")
    void 境界_ちょうど30日は残し1秒過ぎたら消す() {
        UUID exactly30d = enqueueOne("exact");
        UUID over30d = enqueueOne("over");
        UUID recent = enqueueOne("recent");
        setCreatedAt(List.of(exactly30d), now.minusDays(30));
        setCreatedAt(List.of(over30d), now.minusDays(30).minusSeconds(1));
        setCreatedAt(List.of(recent), now.minusDays(29));
        jdbcTemplate.update("UPDATE email_outbox SET status = 'DEAD_LETTER' WHERE id = ?",
                EmailOutboxPayloadLifecycleIT.uuidBytes(over30d));

        purgeBatch.purge();

        assertThat(payloadIsNull(exactly30d)).as("ちょうど30日前は残す").isFalse();
        assertThat(payloadIsNull(over30d)).as("30日+1秒前は NULL").isTrue();
        assertThat(payloadIsNull(recent)).as("29日前は残す").isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM email_outbox WHERE id = ?", String.class,
                EmailOutboxPayloadLifecycleIT.uuidBytes(over30d))).as("状態は変えない").isEqualTo("DEAD_LETTER");
    }

    @Test
    @DisplayName("区切り件数の2倍+1件の期限切れ行も 1 回の purge() で全件 NULL にする")
    void 区切り件数を超えても全件処理する() {
        int total = EmailOutboxPayloadPurgeBatch.BATCH_SIZE * 2 + 1;
        List<UUID> ids = new ArrayList<>(total);
        int chunk = 500;
        for (int start = 0; start < total; start += chunk) {
            List<EmailOutboxRequest> requests = new ArrayList<>();
            for (int i = start; i < Math.min(total, start + chunk); i++) {
                requests.add(request("bulk-" + i));
            }
            ids.addAll(emailOutboxService.enqueueAll(requests));
        }
        assertThat(ids).as("前提: 全件 enqueue").hasSize(total);
        transactionTemplate.executeWithoutResult(s -> entityManager.createNativeQuery(
                        "UPDATE email_outbox SET created_at = :c WHERE source_domain = :d")
                .setParameter("c", now.minusDays(31))
                .setParameter("d", sourceDomain)
                .executeUpdate());

        purgeBatch.purge();

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM email_outbox WHERE source_domain = ? AND payload_json IS NOT NULL",
                Integer.class, sourceDomain);
        assertThat(remaining).as("区切り件数を超えても取り残さない").isZero();
    }

    // ── helpers ────────────────────────────────────────────────

    private EmailOutboxRequest request(String tag) {
        return new EmailOutboxRequest(EmailTemplateKind.SUPPORT_ACCESS_NOTICE.name(), "ja",
                "ac9-" + tag + "@example.com",
                Map.of("subject", "AC9件名", "body", "<p>AC9本文 " + tag + "</p>"),
                sourceDomain, "ev-" + UUID.randomUUID(), null, null, null);
    }

    private UUID enqueueOne(String tag) {
        return emailOutboxService.enqueue(request(tag));
    }

    /** バッチの閾値と同じ Hibernate の束縛経路で created_at を書く。 */
    private void setCreatedAt(List<UUID> ids, LocalDateTime createdAt) {
        transactionTemplate.executeWithoutResult(s -> {
            for (UUID id : ids) {
                entityManager.createNativeQuery("UPDATE email_outbox SET created_at = :c WHERE id = :id")
                        .setParameter("c", createdAt)
                        .setParameter("id", EmailOutboxPayloadLifecycleIT.uuidBytes(id))
                        .executeUpdate();
            }
        });
    }

    private boolean payloadIsNull(UUID id) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM email_outbox WHERE id = ? AND payload_json IS NULL", Integer.class,
                EmailOutboxPayloadLifecycleIT.uuidBytes(id));
        return n != null && n == 1;
    }
}
