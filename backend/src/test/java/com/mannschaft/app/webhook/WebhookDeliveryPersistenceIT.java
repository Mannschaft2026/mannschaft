package com.mannschaft.app.webhook;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.entity.WebhookEventSubscriptionEntity;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogQueryRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.repository.WebhookEventSubscriptionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 送信 Webhook の配信記録と宛先検索を実 MySQL で確かめる（CMP-261225-1649）。
 *
 * <p>claim は別々のトランザクションの commit を伴うので、テスト全体を {@code @Transactional} で包まず、
 * 作った行を {@link #cleanUp()} で消す。送信待ちの取得・回収・掃除は表全体が対象なので、基準時刻を過去（2001年）に置き、
 * 他のテストの行（作成が現在時刻）が条件に入らないようにしている。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("送信 Webhook の配信記録と宛先検索（実 MySQL）")
class WebhookDeliveryPersistenceIT extends AbstractMySqlIntegrationTest {

    private static final Instant NOW = Instant.parse("2001-02-03T04:05:06.123456Z");
    private static final String JOINED = "team.member.joined";
    private static final long SCOPE_ID = 987_654_321L;

    @Autowired
    private WebhookDeliveryLogRepository logRepository;

    @Autowired
    private WebhookDeliveryQueueRepository queueRepository;

    @Autowired
    private WebhookDeliveryLogQueryRepository logQueryRepository;

    @Autowired
    private WebhookEndpointRepository endpointRepository;

    @Autowired
    private WebhookEventSubscriptionRepository subscriptionRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<Long> endpointIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long id : endpointIds) {
            jdbc.update("DELETE FROM webhook_delivery_logs WHERE endpoint_id = ?", id);
            jdbc.update("DELETE FROM webhook_event_subscriptions WHERE endpoint_id = ?", id);
            jdbc.update("DELETE FROM webhook_endpoints WHERE id = ?", id);
        }
    }

    // 記録の作成 -------------------------------------------------------------

    @Test
    @DisplayName("同じ宛先・同じ event_id を2回記録しても1件で、最初の内容が残る")
    void 重複の挿入は1件になる() {
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        Long otherEndpointId = endpoint("TEAM", SCOPE_ID);
        UUID eventId = UUID.randomUUID();

        inTx(() -> {
            queueRepository.insertIfAbsent(endpointId, JOINED, eventId, "{\"n\":1}", NOW);
            queueRepository.insertIfAbsent(endpointId, JOINED, eventId, "{\"n\":2}", NOW.plusSeconds(9));
            queueRepository.insertIfAbsent(otherEndpointId, JOINED, eventId, "{\"n\":3}", NOW);
            return null;
        });

        List<WebhookDeliveryLogEntity> rows = logRepository.findByEndpointIdOrderByCreatedAtDescIdDesc(endpointId, Pageable.ofSize(10)).getContent();
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.getEventId()).isEqualTo(eventId.toString());
            assertThat(row.getEventType()).isEqualTo(JOINED);
            assertThat(row.getRequestPayload()).isEqualTo("{\"n\":1}");
            assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.PENDING);
            assertThat(row.getRetryCount()).isZero();
            assertThat(row.getNextAttemptAt()).isEqualTo(NOW);
        });
        assertThat(jdbc.queryForObject("SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') "
                + "FROM webhook_delivery_logs WHERE endpoint_id = ?", String.class, endpointId))
                .as("作成日時は UTC で入る").isEqualTo("2001-02-03 04:05:06");
        assertThat(logRepository.findByEndpointIdOrderByCreatedAtDescIdDesc(otherEndpointId, Pageable.ofSize(10)).getContent()).hasSize(1);
    }

    // claim -----------------------------------------------------------------

    @Test
    @DisplayName("2つのトランザクションが同時に claim すると別の行を取り、残りが無ければ待たずに空を返す")
    void 同時claimは別の行を取る() {
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        Long first = pending(endpointId, NOW.minusSeconds(2));
        Long second = pending(endpointId, NOW.minusSeconds(1));

        List<Long> claimed = inTx(() -> {
            Long outer = claimNext(UUID.randomUUID(), NOW).orElseThrow();
            // 外側の行ロックを持ったまま、別の接続・別のトランザクションで取る
            Long inner = inTx(() -> claimNext(UUID.randomUUID(), NOW).orElse(null));
            Optional<Long> none = inTx(() -> claimNext(UUID.randomUUID(), NOW));
            assertThat(none).isEmpty();
            return new ArrayList<>(java.util.Arrays.asList(outer, inner));
        });

        assertThat(claimed).containsExactly(first, second);
        assertThat(status(first)).isEqualTo("SENDING");
        assertThat(status(second)).isEqualTo("SENDING");
    }

    @Test
    @DisplayName("送信時刻の1マイクロ秒前には取れず、ちょうどで取れる。再送待ちも同じ")
    void 送信時刻の境界() {
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        Long id = pending(endpointId, NOW);
        assertThat(inTx(() -> claimNext(UUID.randomUUID(), NOW.minusNanos(1000)))).isEmpty();

        UUID token = UUID.randomUUID();
        assertThat(inTx(() -> claimNext(token, NOW))).contains(id);
        inTx(() -> queueRepository.applyClaimedResult(id, token, row -> row.markFailed(500, "HTTP エラー", NOW)));

        Instant retryAt = NOW.plusSeconds(60);
        assertThat(inTx(() -> claimNext(UUID.randomUUID(), retryAt.minusNanos(1000)))).isEmpty();
        assertThat(inTx(() -> claimNext(UUID.randomUUID(), retryAt))).contains(id);
    }

    @Test
    @DisplayName("送信中・成功・失敗の行と、送信時刻の無い旧 RETRYING の行は取らない")
    void 送信待ち以外は取らない() {
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        for (String status : List.of("SENDING", "SUCCESS", "FAILED")) {
            Long id = pending(endpointId, NOW);
            jdbc.update("UPDATE webhook_delivery_logs SET delivery_status = ? WHERE id = ?", status, id);
        }
        Long legacy = pending(endpointId, NOW);
        jdbc.update("UPDATE webhook_delivery_logs SET delivery_status = 'RETRYING', next_attempt_at = NULL "
                + "WHERE id = ?", legacy);

        assertThat(inTx(() -> claimNext(UUID.randomUUID(), NOW))).isEmpty();
    }

    // 結果の更新 --------------------------------------------------------------

    @Test
    @DisplayName("古い claim_token の結果は0行で何も変えず、今の claim_token の結果だけが書かれる")
    void 古いclaimの更新は0行() {
        Long id = pending(endpoint("TEAM", SCOPE_ID), NOW);
        UUID oldToken = UUID.randomUUID();
        inTx(() -> claimNext(oldToken, NOW));
        Instant later = NOW.plus(Duration.ofMinutes(3));
        assertThat(inTx(() -> queueRepository.releaseExpiredClaims(NOW.plusSeconds(1), later))).isEqualTo(1);
        assertThat(inTx(() -> queueRepository.applyClaimedResult(id, oldToken, row -> row.markSucceeded(200))))
                .as("回収された後の古い結果").isZero();

        UUID newToken = UUID.randomUUID();
        assertThat(inTx(() -> claimNext(newToken, later))).contains(id);
        assertThat(inTx(() -> queueRepository.applyClaimedResult(id, oldToken, row -> row.markSucceeded(200))))
                .as("別の世代が送信中のときの古い結果").isZero();
        assertThat(status(id)).isEqualTo("SENDING");

        assertThat(inTx(() -> queueRepository.applyClaimedResult(id, newToken, row -> row.markSucceeded(200))))
                .isEqualTo(1);
        assertThat(status(id)).isEqualTo("SUCCESS");
        assertThat(inTx(() -> queueRepository.applyClaimedResult(id, newToken, row -> row.markSucceeded(200))))
                .as("同じ結果の2回目").isZero();
    }

    // 回収 ------------------------------------------------------------------

    @Test
    @DisplayName("期限より前に claim された行だけを、初回は PENDING・再送は RETRYING に戻す")
    void 期限切れclaimを回収する() {
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        Long expiredFirst = pending(endpointId, NOW.minusSeconds(30));
        Long expiredRetry = pending(endpointId, NOW.minusSeconds(20));
        Long exactly = pending(endpointId, NOW.minusSeconds(10));
        jdbc.update("UPDATE webhook_delivery_logs SET retry_count = 2 WHERE id = ?", expiredRetry);
        Instant border = NOW.plusSeconds(100);
        inTx(() -> claimNext(UUID.randomUUID(), border.minusNanos(1000)));
        inTx(() -> claimNext(UUID.randomUUID(), border.minusNanos(1000)));
        inTx(() -> claimNext(UUID.randomUUID(), border));

        assertThat(inTx(() -> queueRepository.releaseExpiredClaims(border, border.plusSeconds(120)))).isEqualTo(2);

        assertThat(status(expiredFirst)).isEqualTo("PENDING");
        assertThat(status(expiredRetry)).isEqualTo("RETRYING");
        assertThat(status(exactly)).isEqualTo("SENDING");
        WebhookDeliveryLogEntity released = logRepository.findById(expiredRetry).orElseThrow();
        assertThat(released.getClaimToken()).isNull();
        assertThat(released.getClaimedAt()).isNull();
        assertThat(released.getRetryCount()).as("回収は失敗に数えない").isEqualTo(2);
        assertThat(inTx(() -> claimNext(UUID.randomUUID(), border.plusSeconds(120)))).isPresent();
        assertThat(inTx(() -> claimNext(UUID.randomUUID(), border.plusSeconds(120)))).isPresent();
    }

    // 掃除 ------------------------------------------------------------------

    @Test
    @DisplayName("30日を過ぎた記録だけを上限件数ずつ消し、30日ちょうどの記録は残す")
    void 三十日の境界で消す() {
        // created_at は本番では秒精度なので、秒ちょうどで境界を作る
        Instant border = Instant.parse("2001-01-04T04:05:06Z");
        Long endpointId = endpoint("TEAM", SCOPE_ID);
        pending(endpointId, border.minusSeconds(3));
        pending(endpointId, border.minusSeconds(2));
        Long lastOld = pending(endpointId, border.minusSeconds(1));
        Long kept = pending(endpointId, border);

        assertThat(inTx(() -> logQueryRepository.deleteOlderThan(border, 2))).isEqualTo(2);
        assertThat(ids(endpointId)).as("古い順に消える").containsExactly(lastOld, kept);
        assertThat(inTx(() -> logQueryRepository.deleteOlderThan(border, 2))).isEqualTo(1);
        assertThat(inTx(() -> logQueryRepository.deleteOlderThan(border, 2))).isZero();
        assertThat(ids(endpointId)).containsExactly(kept);
    }

    // 宛先の検索 --------------------------------------------------------------

    @Test
    @DisplayName("その scope で有効かつ購読中の宛先だけを返す")
    void 対象の宛先だけを返す() {
        Long target = subscribed(endpoint("TEAM", SCOPE_ID), JOINED, "team.member.left");
        Long target2 = subscribed(endpoint("TEAM", SCOPE_ID), JOINED);
        subscribed(endpoint("TEAM", SCOPE_ID + 1), JOINED);
        subscribed(endpoint("ORGANIZATION", SCOPE_ID), JOINED, "organization.member.joined");
        subscribed(endpoint("TEAM", SCOPE_ID), "team.member.left");
        endpoint("TEAM", SCOPE_ID);
        Long inactive = subscribed(endpoint("TEAM", SCOPE_ID), JOINED);
        jdbc.update("UPDATE webhook_endpoints SET is_active = 0 WHERE id = ?", inactive);
        Long deleted = subscribed(endpoint("TEAM", SCOPE_ID), JOINED);
        jdbc.update("UPDATE webhook_endpoints SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", deleted);

        assertThat(endpointRepository.findDeliveryTargets("TEAM", SCOPE_ID, JOINED))
                .extracting(WebhookEndpointEntity::getId).containsExactly(target, target2);
        assertThat(endpointRepository.findDeliveryTargets("TEAM", SCOPE_ID, "team.event.created")).isEmpty();
    }

    // migration ---------------------------------------------------------------

    @Test
    @DisplayName("既存行のある表に migration を当てると、形式は GENERIC、足した日時は NULL、索引は承認どおりになる")
    void 既存行のある表にmigrationが当たる() throws Exception {
        // アプリの表と混ざらないよう、共有コンテナの中に専用のスキーマを作る
        String schema = "webhook_delivery_migration_it";
        String schemaUrl = MYSQL.getJdbcUrl().replace("/" + MYSQL.getDatabaseName(), "/" + schema);
        assertThat(schemaUrl).contains(schema);
        try (var admin = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement adminStatement = admin.createStatement()) {
            adminStatement.execute("DROP DATABASE IF EXISTS " + schema);
            adminStatement.execute("CREATE DATABASE " + schema);
            try (var connection = DriverManager.getConnection(schemaUrl, "root", MYSQL.getPassword());
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE users (id BIGINT UNSIGNED NOT NULL PRIMARY KEY)");
                statement.execute("INSERT INTO users VALUES (1)");
                ScriptUtils.executeSqlScript(connection,
                        new ClassPathResource("db/migration/V11.147__create_webhook_endpoints.sql"));
                ScriptUtils.executeSqlScript(connection,
                        new ClassPathResource("db/migration/V11.149__create_webhook_delivery_logs.sql"));
                statement.execute("INSERT INTO webhook_endpoints (id, scope_type, scope_id, name, url, signing_secret,"
                        + " created_by, created_at, updated_at) VALUES (1, 'TEAM', 1, '既存', 'https://203.0.113.10/',"
                        + " 's', 1, '2026-01-01', '2026-01-01')");
                statement.execute("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id,"
                        + " delivery_status, created_at, updated_at) VALUES"
                        + " (1, 'team.member.joined', UUID(), 'RETRYING', '2026-01-01', '2026-01-01'),"
                        + " (1, 'team.member.joined', UUID(), 'FAILED', '2026-01-01', '2026-01-01')");

                Resource[] migration = new PathMatchingResourcePatternResolver()
                        .getResources("classpath:db/migration/V*__add_webhook_delivery_queue_columns.sql");
                assertThat(migration).as("配信待ち行列の migration").hasSize(1);
                ScriptUtils.executeSqlScript(connection, migration[0]);

                assertThat(column(statement, "SELECT CONCAT_WS('/', delivery_format, IFNULL(auto_disabled_at, 'NULL'))"
                        + " FROM webhook_endpoints")).containsExactly("GENERIC/NULL");
                assertThat(column(statement, "SELECT CONCAT_WS('/', IFNULL(next_attempt_at, 'NULL'),"
                        + " IFNULL(claim_token, 'NULL'), IFNULL(claimed_at, 'NULL')) FROM webhook_delivery_logs"))
                        .containsExactly("NULL/NULL/NULL", "NULL/NULL/NULL");
                assertThat(indexes(statement, schema)).contains(
                        "uq_wdl_endpoint_event/0/endpoint_id,event_id",
                        "idx_wdl_status_next/1/delivery_status,next_attempt_at",
                        "idx_wdl_created/1/created_at");
            } finally {
                adminStatement.execute("DROP DATABASE " + schema);
            }
        }
    }

    @Test
    @DisplayName("Entity から作られるテスト用の表にも、migration と同じ索引がある")
    void Entity由来の表にも同じ索引がある() {
        assertThat(jdbc.queryForList(INDEX_SQL, String.class, MYSQL.getDatabaseName())).contains(
                "uq_wdl_endpoint_event/0/endpoint_id,event_id",
                "idx_wdl_status_next/1/delivery_status,next_attempt_at",
                "idx_wdl_created/1/created_at");
    }

    // 補助 ------------------------------------------------------------------

    private static final String INDEX_SQL = "SELECT CONCAT(INDEX_NAME, '/', NON_UNIQUE, '/',"
            + " GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)) FROM information_schema.STATISTICS"
            + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = 'webhook_delivery_logs' GROUP BY INDEX_NAME, NON_UNIQUE";

    private static List<String> indexes(Statement statement, String schema) throws Exception {
        return column(statement, INDEX_SQL.replace("?", "'" + schema + "'"));
    }

    private static List<String> column(Statement statement, String sql) throws Exception {
        List<String> values = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    /** 後続の配信処理と同じく、READ COMMITTED の独立したトランザクションで実行して commit する。 */
    private <T> T inTx(Supplier<T> action) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx.execute(status -> action.get());
    }

    private Optional<Long> claimNext(UUID token, Instant now) {
        Optional<WebhookDeliveryLogEntity> row = queueRepository.lockNextDue(now);
        row.ifPresent(r -> {
            r.claim(token, now);
            queueRepository.flush();
        });
        return row.map(WebhookDeliveryLogEntity::getId);
    }

    private Long endpoint(String scopeType, long scopeId) {
        Long id = endpointRepository.saveAndFlush(WebhookEndpointEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).name("宛先").url("https://203.0.113.10/hook")
                .signingSecret("secret").createdBy(1L).build()).getId();
        endpointIds.add(id);
        return id;
    }

    private Long subscribed(Long endpointId, String... eventTypes) {
        for (String eventType : eventTypes) {
            subscriptionRepository.saveAndFlush(WebhookEventSubscriptionEntity.builder()
                    .endpointId(endpointId).eventType(eventType).build());
        }
        return endpointId;
    }

    /** {@code at} に作られ、{@code at} から送れる PENDING の行。検索の対象になる SQL と別に、生 SQL で作る。 */
    private Long pending(Long endpointId, Instant at) {
        String eventId = UUID.randomUUID().toString();
        java.time.LocalDateTime utc = java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC);
        jdbc.update("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, request_payload,"
                + " delivery_status, retry_count, next_attempt_at, created_at, updated_at)"
                + " VALUES (?, ?, ?, '{}', 'PENDING', 0, ?, ?, ?)", endpointId, JOINED, eventId, utc, utc, utc);
        return jdbc.queryForObject("SELECT id FROM webhook_delivery_logs WHERE event_id = ?", Long.class, eventId);
    }

    private String status(Long id) {
        return jdbc.queryForObject("SELECT delivery_status FROM webhook_delivery_logs WHERE id = ?",
                String.class, id);
    }

    private List<Long> ids(Long endpointId) {
        return jdbc.queryForList("SELECT id FROM webhook_delivery_logs WHERE endpoint_id = ? ORDER BY id",
                Long.class, endpointId);
    }
}
