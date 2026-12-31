package com.mannschaft.app.webhook;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.service.WebhookDeliveryService;
import com.mannschaft.app.webhook.service.ApiKeyService;
import com.mannschaft.app.webhook.service.ApiKeyService.IssueApiKeyRequest;
import com.mannschaft.app.webhook.service.IncomingWebhookService;
import com.mannschaft.app.webhook.service.IncomingWebhookService.CreateIncomingWebhookRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService;
import com.mannschaft.app.webhook.service.WebhookEndpointService.CreateWebhookEndpointRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService.UpdateWebhookEndpointRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService.WebhookEndpointResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 送信 Webhook の管理操作が、同時の操作・配信結果の記録と重なっても壊れないことを実 MySQL で確かめる。
 *
 * <p>別々のトランザクションの commit を伴うので {@code @Transactional} で包まず、作った行は
 * {@link #cleanUp()} で消す。先行側が行ロックを持つ間に後続を走らせ、待たされたことを確かめてから commit する。
 * 待ち合わせには外部キーの共有ロックも関わるので、Flyway の実スキーマで動かす。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("送信 Webhook の管理操作の競合（実 MySQL）")
class WebhookManagementConcurrencyIT extends AbstractFlywaySchemaIntegrationTest {

    @Autowired
    private WebhookDeliveryService deliveryService;

    @Autowired
    private WebhookEndpointService endpointService;

    @Autowired
    private WebhookEndpointRepository endpointRepository;

    @Autowired
    private WebhookDeliveryQueueRepository deliveryQueueRepository;

    @Autowired
    private IncomingWebhookService incomingService;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private Long adminId;
    private Long teamId;
    private Long endpointId;
    private Long deliveryLogId;

    @BeforeEach
    void setUp() {
        String nonce = UUID.randomUUID().toString().substring(0, 8);
        RoleSeedSupport.ensureCanonical(jdbc, "ADMIN");
        String email = "webhook-race-" + nonce + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                + "is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, "
                + "encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, "
                + "care_notification_enabled, offline_only, created_at, updated_at) "
                + "VALUES (?, ?, '競合', 'テスト', '競合 テスト', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup());
        adminId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
        jdbc.update("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                + "created_at, updated_at) VALUES (?, 'PUBLIC', 1, 0, 0, ?, NOW(), NOW())", nonce, "wh-" + nonce);
        teamId = jdbc.queryForObject("SELECT id FROM teams WHERE slug = ?", Long.class, "wh-" + nonce);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null));
        jdbc.update("INSERT INTO webhook_endpoints (scope_type, scope_id, name, url, signing_secret, is_active, "
                + "timeout_ms, consecutive_failure_count, delivery_format, created_by, version, created_at, updated_at) "
                + "VALUES ('TEAM', ?, '競合', 'https://203.0.113.10/hook', 'secret', 1, 5000, 0, 'GENERIC', ?, 0, "
                + "NOW(), NOW())", teamId, adminId);
        endpointId = jdbc.queryForObject("SELECT id FROM webhook_endpoints WHERE scope_id = ? AND scope_type = 'TEAM'",
                Long.class, teamId);
        jdbc.update("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, request_payload, "
                + "delivery_status, retry_count, created_at, updated_at) "
                + "VALUES (?, 'team.member.joined', UUID(), '{}', 'FAILED', 3, NOW(), NOW())", endpointId);
        deliveryLogId = jdbc.queryForObject("SELECT id FROM webhook_delivery_logs WHERE endpoint_id = ?",
                Long.class, endpointId);
    }

    @AfterEach
    void cleanUp() {
        executor.shutdownNow();
        jdbc.update("DELETE FROM webhook_delivery_logs WHERE endpoint_id = ?", endpointId);
        jdbc.update("DELETE FROM webhook_event_subscriptions WHERE endpoint_id = ?", endpointId);
        for (String table : List.of("webhook_endpoints", "incoming_webhook_tokens", "api_keys")) {
            jdbc.update("DELETE FROM " + table + " WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
        }
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM users WHERE id = ?", adminId);
    }

    @Test
    @DisplayName("手動再送を同時に2回押しても、受け付けは1回だけで、後の1回は409になる")
    void 同時の手動再送は1回だけ受け付ける() throws Exception {
        Future<Object> second = whileHoldingLocks(
                () -> deliveryService.retryDelivery(adminId, deliveryLogId),
                () -> {
                    deliveryService.retryDelivery(adminId, deliveryLogId);
                    return null;
                });

        assertThatThrownBy(() -> second.get(20, TimeUnit.SECONDS))
                .hasCauseInstanceOf(BusinessException.class)
                .cause().extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("WEBHOOK_017");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM webhook_delivery_logs WHERE endpoint_id = ? "
                + "AND delivery_status = 'PENDING' AND retry_count = 0", Integer.class, endpointId)).isEqualTo(1);
    }

    @Test
    @DisplayName("配信結果の記録と重なった宛先の更新は、記録された失敗回数・自動停止を巻き戻さない")
    void 宛先の更新は配信結果を巻き戻さない() throws Exception {
        Future<WebhookEndpointResponse> update = whileHoldingLocks(
                () -> jdbc.update("UPDATE webhook_endpoints SET consecutive_failure_count = 10, is_active = 0, "
                        + "auto_disabled_at = NOW(6), version = version + 1 WHERE id = ?", endpointId),
                () -> endpointService.updateEndpoint(adminId, endpointId,
                        new UpdateWebhookEndpointRequest("改名", null, null, null, null, null, null)).getData());

        WebhookEndpointResponse response = update.get(20, TimeUnit.SECONDS);

        assertThat(response.name()).isEqualTo("改名");
        assertThat(response.isActive()).isFalse();
        assertThat(response.failureCount()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM webhook_endpoints WHERE id = ? AND name = '改名' "
                + "AND is_active = 0 AND consecutive_failure_count = 10 AND auto_disabled_at IS NOT NULL",
                Integer.class, endpointId)).isEqualTo(1);
    }

    @Test
    @DisplayName("同じ種別を足す更新が重なっても、どちらも成功して購読は1件になる")
    void 同時の購読追加は1件になる() throws Exception {
        UpdateWebhookEndpointRequest request = new UpdateWebhookEndpointRequest(
                null, null, null, null, null, List.of("team.member.joined"), null);

        Future<WebhookEndpointResponse> second = whileHoldingLocks(
                () -> endpointService.updateEndpoint(adminId, endpointId, request),
                () -> endpointService.updateEndpoint(adminId, endpointId, request).getData());

        assertThat(second.get(20, TimeUnit.SECONDS).eventTypes()).containsExactly("team.member.joined");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM webhook_event_subscriptions WHERE endpoint_id = ?",
                Integer.class, endpointId)).isEqualTo(1);
    }

    @Test
    @DisplayName("記録の commit 前に一時停止と再開が重なっても、記録の後に順に進み、その配信は送らずに終わる")
    void 記録と重なった一時停止と再開() throws Exception {
        jdbc.update("INSERT INTO webhook_event_subscriptions (endpoint_id, event_type, created_at) "
                + "VALUES (?, 'team.member.joined', NOW())", endpointId);
        UUID eventId = UUID.randomUUID();

        Future<WebhookEndpointResponse> resumed = whileHoldingLocks(
                () -> endpointRepository.findDeliveryTargets("TEAM", teamId, "team.member.joined").forEach(target ->
                        deliveryQueueRepository.insertIfAbsent(target.getId(), "team.member.joined", eventId, "{}",
                                Instant.now())),
                () -> {
                    endpointService.updateEndpoint(adminId, endpointId, activeOnly(false));
                    return endpointService.updateEndpoint(adminId, endpointId, activeOnly(true)).getData();
                });

        assertThat(resumed.get(20, TimeUnit.SECONDS).isActive()).isTrue();
        assertThat(jdbc.queryForMap("SELECT delivery_status, error_message, next_attempt_at "
                + "FROM webhook_delivery_logs WHERE endpoint_id = ? AND event_id = ?", endpointId, eventId.toString()))
                .containsEntry("delivery_status", "FAILED")
                .containsEntry("error_message", "ENDPOINT_STOPPED")
                .containsEntry("next_attempt_at", null);
    }

    private static UpdateWebhookEndpointRequest activeOnly(boolean active) {
        return new UpdateWebhookEndpointRequest(null, null, null, null, active, null, null);
    }

    @Test
    @DisplayName("上限まで残り1件のときに作成が重なると、後の1件は上限超過（WEBHOOK_004・006・008）になり、上限を超えない")
    void 同時の作成でも上限を超えない() throws Exception {
        fill("webhook_endpoints", 10, () -> createEndpoint());
        assertSecondCreateRejected(this::createEndpoint, "webhook_endpoints", 10, "WEBHOOK_004");
        fill("incoming_webhook_tokens", 5, () -> createIncoming());
        assertSecondCreateRejected(this::createIncoming, "incoming_webhook_tokens", 5, "WEBHOOK_006");
        fill("api_keys", 5, () -> issueApiKey());
        assertSecondCreateRejected(this::issueApiKey, "api_keys", 5, "WEBHOOK_008");
    }

    @Test
    @DisplayName("上限に余裕があれば、作成が重なってもどちらも成功する")
    void 余裕があれば同時の作成はどちらも成功する() throws Exception {
        Future<Object> second = whileHoldingLocks(this::createEndpoint, () -> {
            createEndpoint();
            return null;
        });

        second.get(20, TimeUnit.SECONDS);
        assertThat(rows("webhook_endpoints")).isEqualTo(3);
    }

    private void assertSecondCreateRejected(Runnable create, String table, int limit, String code) {
        Future<Object> second = whileHoldingLocks(create, () -> {
            create.run();
            return null;
        });
        assertThatThrownBy(() -> second.get(20, TimeUnit.SECONDS))
                .hasCauseInstanceOf(BusinessException.class)
                .cause().extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo(code);
        assertThat(rows(table)).isEqualTo(limit);
    }

    /** 上限まで残り1件にする。 */
    private void fill(String table, int limit, Runnable create) {
        while (rows(table) < limit - 1) {
            create.run();
        }
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE scope_type = 'TEAM' AND scope_id = ?",
                Integer.class, teamId);
    }

    private void createEndpoint() {
        endpointService.createEndpoint(adminId, new CreateWebhookEndpointRequest(
                "TEAM", teamId, "競合", "https://203.0.113.10/hook", null, null, List.of(), null));
    }

    private void createIncoming() {
        incomingService.createToken(adminId, new CreateIncomingWebhookRequest("TEAM", teamId, "競合", null, null));
    }

    private void issueApiKey() {
        apiKeyService.issueApiKey(adminId, new IssueApiKeyRequest(
                "TEAM", teamId, "競合", null, ApiKeyScopePermission.READ_ONLY, null));
    }

    /** {@code first} を実行して commit する前に {@code second} を別スレッドで始め、待たされたことを確かめて commit する。 */
    private <T> Future<T> whileHoldingLocks(Runnable first, Callable<T> second) {
        return new TransactionTemplate(transactionManager).execute(tx -> {
            first.run();
            em.flush();
            Future<T> future = executor.submit(second);
            assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                    .as("先行側の行ロックを待つ").isInstanceOf(TimeoutException.class);
            return future;
        });
    }
}
