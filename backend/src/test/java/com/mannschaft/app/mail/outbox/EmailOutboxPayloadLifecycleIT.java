package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sesv2.model.MessageRejectedException;

import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261230-1648 試練: 送信処理（{@link EmailOutboxService#processOne}）での payload の寿命。
 *
 * <h2>受け入れ条件</h2>
 * <ul>
 *   <li>AC-5: 送信成功で SENT にする同じトランザクションで payload_json を NULL にする</li>
 *   <li>AC-7: 恒久失敗で DEAD_LETTER になった行は payload を保持し、retry → processOne で元の描画内容のまま送られる</li>
 *   <li>AC-8（前半）: payload_json が NULL の PENDING 行は送らずに DEAD_LETTER にし、last_error に {@code PAYLOAD_PURGED} を含める
 *       （送信境界は呼ばれない。空の変数で描画した本文を送らない）</li>
 *   <li>行を読んだ後に別トランザクションで消した payload_json は、送信失敗のバックオフ保存でも
 *       管理者の再キューでも書き戻されない</li>
 *   <li>空の変数でも payload_json は非 NULL で保存され（NULL は「消去済み」だけ）、送信できる</li>
 * </ul>
 *
 * <h2>モックの範囲</h2>
 * <p>外部境界の {@link EmailTransport} だけを差し替える。TestContext を分岐させないよう {@code @MockitoBean} は使わず、
 * {@code MfaEmailOutboxDeliveryIT} と同じく実 {@code EmailOutboxServiceImpl} の {@code emailTransport} フィールドを
 * 捕捉用実装へ一時的に差し替え、{@link AfterEach} で戻す。DB・暗号化・レンダラ・恒久失敗の判定（{@link SesExceptionClassifier}）
 * は実物。行は実 {@code enqueue} で作り、状態と payload は JDBC で再読込して確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261230-1648 メール受け箱の payload の寿命（送信成功で消す・DEAD_LETTER は保持・消えた行は送らない）")
class EmailOutboxPayloadLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private EmailOutboxService emailOutboxService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private EmailOutboxRepository repository;
    @Autowired
    private EmailOutboxAdminService adminService;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private Object outboxTarget;
    private EmailTransport originalTransport;
    private String sourceDomain;

    /** 送信境界（外部）の捕捉用実装。{@link #failPermanently} の間は SES の恒久失敗を投げる。 */
    static final class CapturingTransport implements EmailTransport {
        record Sent(String to, String subject, String html) {
        }

        final List<Sent> sent = new CopyOnWriteArrayList<>();
        volatile boolean failPermanently;
        /** 非 null の間は、この処理を実行してから一時失敗を投げる（送信中の割り込みを再現する）。 */
        volatile Runnable beforeTransientFailure;

        @Override
        public String send(String toAddress, String subject, String htmlBody) {
            if (beforeTransientFailure != null) {
                beforeTransientFailure.run();
                throw new IllegalStateException("temporary send failure");
            }
            if (failPermanently) {
                throw MessageRejectedException.builder().message("Message rejected: address not verified").build();
            }
            sent.add(new Sent(toAddress, subject, htmlBody));
            return "CAPTURED-" + UUID.randomUUID();
        }
    }

    @BeforeEach
    void setUp() {
        sourceDomain = "t1648-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void restore() {
        if (outboxTarget != null && originalTransport != null) {
            ReflectionTestUtils.setField(outboxTarget, "emailTransport", originalTransport);
        }
        outboxTarget = null;
        originalTransport = null;
        jdbcTemplate.update("DELETE FROM email_outbox WHERE source_domain = ?", sourceDomain);
    }

    private CapturingTransport captureTransport() {
        outboxTarget = AopTestUtils.getUltimateTargetObject(emailOutboxService);
        originalTransport = (EmailTransport) ReflectionTestUtils.getField(outboxTarget, "emailTransport");
        CapturingTransport capture = new CapturingTransport();
        ReflectionTestUtils.setField(outboxTarget, "emailTransport", capture);
        return capture;
    }

    // ═════════════════════════════════════════════════════════════
    // AC-5 送信成功で payload を消す
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5 processOne の送信成功後、再読込した行は SENT で payload_json が NULL")
    void 送信成功でpayloadを消す() {
        CapturingTransport capture = captureTransport();
        UUID id = enqueue(EmailTemplateKind.SUPPORT_ACCESS_NOTICE, "ac5-sent@example.com",
                Map.of("subject", "AC5件名", "body", "<p>AC5本文 https://example.com/reset/ac5-secret</p>"));

        emailOutboxService.processOne(id);

        assertThat(capture.sent).as("前提: 送信境界に 1 通渡った").hasSize(1);
        assertThat(statusOf(id)).as("AC-5 SENT").isEqualTo("SENT");
        assertThat(payloadIsNull(id)).as("AC-5 送信成功で payload_json が NULL").isTrue();
    }

    // ═════════════════════════════════════════════════════════════
    // AC-7 DEAD_LETTER は payload を保持し、再送で元の内容が届く
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-7 恒久失敗の DEAD_LETTER は payload を保持し、retry→processOne で元の件名・本文が送信境界に渡る")
    void DEAD_LETTERはpayloadを保持して再送できる() throws Exception {
        CapturingTransport capture = captureTransport();
        String subject = "AC7件名";
        String html = "<p>AC7本文 https://example.com/reset/ac7-secret</p>";
        UUID id = enqueue(EmailTemplateKind.SUPPORT_ACCESS_NOTICE, "ac7-dead@example.com",
                Map.of("subject", subject, "body", html));

        capture.failPermanently = true;
        emailOutboxService.processOne(id);

        assertThat(statusOf(id)).as("前提: 恒久失敗で DEAD_LETTER").isEqualTo("DEAD_LETTER");
        assertThat(payloadIsNull(id)).as("AC-7 DEAD_LETTER は payload を保持する").isFalse();

        mockMvc.perform(post("/api/v1/system-admin/email-outbox/" + id + "/retry"))
                .andExpect(status().isNoContent());
        assertThat(statusOf(id)).as("前提: retry で PENDING に戻る").isEqualTo("PENDING");

        capture.failPermanently = false;
        emailOutboxService.processOne(id);

        assertThat(capture.sent).as("AC-7 再送で 1 通").hasSize(1);
        CapturingTransport.Sent mail = capture.sent.get(0);
        assertThat(mail.to()).as("AC-7 宛先").isEqualTo("ac7-dead@example.com");
        assertThat(mail.subject()).as("AC-7 元の件名").isEqualTo(subject);
        assertThat(mail.html()).as("AC-7 元の本文").isEqualTo(html);
        assertThat(statusOf(id)).as("AC-7 再送後は SENT").isEqualTo("SENT");
        assertThat(payloadIsNull(id)).as("AC-7 再送成功で payload_json が NULL").isTrue();
    }

    // ═════════════════════════════════════════════════════════════
    // AC-8（前半） payload を失った PENDING 行は送らない
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-8 {0}")
    @EnumSource(value = EmailTemplateKind.class, names = {"VERIFICATION", "PASSWORD_RESET", "SUPPORT_ACCESS_NOTICE"})
    @DisplayName("AC-8 payload_json が NULL の PENDING 行は送信境界を呼ばず DEAD_LETTER・last_error に PAYLOAD_PURGED")
    void payloadなしのPENDINGは送らない(EmailTemplateKind kind) {
        CapturingTransport capture = captureTransport();
        UUID id = enqueue(kind, "ac8-purged@example.com",
                Map.of("subject", "AC8件名", "body", "<p>AC8本文</p>",
                        "verifyUrl", "https://example.com/v/ac8", "resetUrl", "https://example.com/r/ac8"));
        jdbcTemplate.update("UPDATE email_outbox SET payload_json = NULL WHERE id = ?", uuidBytes(id));

        emailOutboxService.processOne(id);

        assertThat(capture.sent).as("AC-8 送信境界は呼ばれない（空の変数で描画したメールを送らない）").isEmpty();
        assertThat(statusOf(id)).as("AC-8 DEAD_LETTER（バックオフで PENDING に残さない）").isEqualTo("DEAD_LETTER");
        assertThat(lastErrorOf(id)).as("AC-8 last_error に理由").contains("PAYLOAD_PURGED");
    }

    // ═════════════════════════════════════════════════════════════
    // 消した payload は書き戻されない
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("送信中に30日パージが commit しても、一時失敗のバックオフ保存は payload_json を書き戻さない")
    void バックオフ保存は消したpayloadを書き戻さない() {
        CapturingTransport capture = captureTransport();
        UUID id = enqueue(EmailTemplateKind.SUPPORT_ACCESS_NOTICE, "race-backoff@example.com",
                Map.of("subject", "競合件名", "body", "<p>競合本文 https://example.com/reset/race-secret</p>"));
        makeExpired(id);
        // processOne が行を読んだ後、保存する前に別トランザクションで消去する
        capture.beforeTransientFailure = () -> purgeExpiredInNewTransaction(id);

        emailOutboxService.processOne(id);

        assertThat(statusOf(id)).as("前提: 一時失敗で PENDING").isEqualTo("PENDING");
        assertThat(retryCountOf(id)).as("前提: バックオフが保存された").isEqualTo(1);
        assertThat(payloadIsNull(id)).as("消した本文は書き戻されない").isTrue();
    }

    @Test
    @DisplayName("再キューが行を読んだ後に30日パージが commit しても、再キューの保存は payload_json を書き戻さない")
    void 再キューは消したpayloadを書き戻さない() {
        CapturingTransport capture = captureTransport();
        UUID id = enqueue(EmailTemplateKind.SUPPORT_ACCESS_NOTICE, "race-retry@example.com",
                Map.of("subject", "競合件名", "body", "<p>競合本文 https://example.com/reset/race-secret</p>"));
        capture.failPermanently = true;
        emailOutboxService.processOne(id);
        assertThat(statusOf(id)).as("前提: DEAD_LETTER").isEqualTo("DEAD_LETTER");
        makeExpired(id);

        transactionTemplate.executeWithoutResult(s -> {
            // 再キュー側が消去前の値を読み込んだ状態を作る（以降の findById は同じ管理 Entity を返す）
            assertThat(repository.findById(id).orElseThrow().getPayloadJson()).isNotNull();
            purgeExpiredInNewTransaction(id);
            adminService.retryDeadLetter(id, 1L, "127.0.0.1", "it");
        });

        assertThat(statusOf(id)).as("前提: 再キューの保存は commit された").isEqualTo("PENDING");
        assertThat(payloadIsNull(id)).as("消した本文は書き戻されない").isTrue();
    }

    // ═════════════════════════════════════════════════════════════
    // 空の変数は「消去済み」ではない
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "bulk={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("空の変数でも enqueue / enqueueAll は payload_json を保存し、PAYLOAD_PURGED にせず送る")
    void 空の変数でも保存して送る(boolean bulk) {
        CapturingTransport capture = captureTransport();
        EmailOutboxRequest request = new EmailOutboxRequest(
                EmailTemplateKind.VERIFICATION.name(), "ja", "empty-vars@example.com", Map.of(), sourceDomain,
                "ev-" + UUID.randomUUID(), null, null, null);

        UUID id = bulk
                ? emailOutboxService.enqueueAll(List.of(request)).get(0)
                : emailOutboxService.enqueue(request);

        assertThat(payloadIsNull(id)).as("空の変数も暗号化して保存する").isFalse();

        emailOutboxService.processOne(id);

        assertThat(capture.sent).as("消去済み扱いにせず送る").hasSize(1);
        assertThat(statusOf(id)).isEqualTo("SENT");
    }

    // ── helpers ────────────────────────────────────────────────

    /** パージ対象にするため created_at を十分過去にする。 */
    private void makeExpired(UUID id) {
        jdbcTemplate.update("UPDATE email_outbox SET created_at = '2000-01-01 00:00:00' WHERE id = ?",
                uuidBytes(id));
    }

    /** 30日パージと同じクエリを、呼び出し元と別のトランザクションで commit する。 */
    private void purgeExpiredInNewTransaction(UUID id) {
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Integer purged = requiresNew.execute(s ->
                repository.purgePayloadBefore(LocalDateTime.of(2001, 1, 1, 0, 0), 500));
        assertThat(purged).as("前提: 別トランザクションで消去した").isPositive();
        // 呼び出し元のトランザクションは消去前のスナップショットを持つ（REPEATABLE READ）ため、
        // commit の確認は新しいトランザクションで読む
        Boolean purgeCommitted = requiresNew.execute(s -> payloadIsNull(id));
        assertThat(purgeCommitted)
                .as("前提: 別トランザクションの消去が commit 済み").isTrue();
    }

    private int retryCountOf(UUID id) {
        return jdbcTemplate.queryForObject("SELECT retry_count FROM email_outbox WHERE id = ?", Integer.class,
                uuidBytes(id));
    }

    private UUID enqueue(EmailTemplateKind kind, String to, Map<String, String> payload) {
        return emailOutboxService.enqueue(new EmailOutboxRequest(
                kind.name(), "ja", to, payload, sourceDomain,
                "ev-" + UUID.randomUUID(), null, null, null));
    }

    private String statusOf(UUID id) {
        return jdbcTemplate.queryForObject("SELECT status FROM email_outbox WHERE id = ?", String.class, uuidBytes(id));
    }

    private String lastErrorOf(UUID id) {
        return jdbcTemplate.queryForObject("SELECT last_error FROM email_outbox WHERE id = ?", String.class,
                uuidBytes(id));
    }

    private boolean payloadIsNull(UUID id) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM email_outbox WHERE id = ? AND payload_json IS NULL", Integer.class, uuidBytes(id));
        return n != null && n == 1;
    }

    static byte[] uuidBytes(UUID id) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(id.getMostSignificantBits());
        bb.putLong(id.getLeastSignificantBits());
        return bb.array();
    }
}
