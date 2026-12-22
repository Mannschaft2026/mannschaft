package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-0206 AC-45c（B1・B3）: 1 件ずつ加算する経路の SQL 回数を測る。
 *
 * <p>B1（{@code PhotoService} の写真 N 枚）と B3（{@code ChatAttachmentService#recordAttachmentUpload} の添付 N 件）は、
 * 1 つの取引の中で 1 件ごとに {@link StorageQuotaService#recordUpload} を呼ぶ（B 群の確定時判定は別件 CMP-261218-1631、
 * 一括の加算は別件 CMP-261218-1632）。経路固有の SQL（写真・添付の INSERT）は本件で変わらないため、ここでは
 * その 1 件ごとの呼び出しを同じ形（同じ取引で N 回）で再現し、契約・プランへの SELECT と契約の UPDATE の回数を数える。</p>
 *
 * <p>判定は「1 件あたりの増分が一定（N に比例し、N+1 問題を超える増え方をしない）」こと。値そのものは PR 本文に
 * 変更前（分岐点）と並べて示す（増加は許すが隠さない。陣立て書 AC-45c）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 AC-45c 1 件ずつの加算（B1 写真・B3 チャット添付）の SQL 回数")
class StorageQuotaPerItemUploadSqlCountIT extends AbstractMySqlIntegrationTest {

    @Autowired private StorageQuotaService quotaService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long id : subscriptions) {
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", id);
            jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", id);
        }
        for (Long id : plans) {
            jdbc.update("DELETE FROM storage_plans WHERE id = ?", id);
        }
    }

    @Test
    @DisplayName("B1 サッカー部のアルバムに写真を N 枚（N=1..3）上げると、契約・プランへの SELECT と契約の UPDATE は 1 枚ごとに同じ数だけ増える")
    void B1_写真N枚の加算() {
        assertPerItemLinear(StorageScopeType.TEAM, StorageFeatureType.GALLERY, "photos", "B1");
    }

    @Test
    @DisplayName("B3 チャットに添付を N 件（N=1..3）送ると、契約・プランへの SELECT と契約の UPDATE は 1 件ごとに同じ数だけ増える")
    void B3_チャット添付N件の加算() {
        assertPerItemLinear(StorageScopeType.TEAM, StorageFeatureType.CHAT, "chat_message_attachments", "B3");
    }

    private void assertPerItemLinear(StorageScopeType scopeType, StorageFeatureType feature, String refType,
                                     String label) {
        long[] subSelects = new long[4];
        long[] planSelects = new long[4];
        long[] subUpdates = new long[4];
        for (int n = 1; n <= 3; n++) {
            long scopeId = prepare(scopeType);
            int items = n;
            List<String> sqls = capture(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                for (int i = 0; i < items; i++) {
                    quotaService.recordUpload(scopeType, scopeId, 10L, feature, refType, 1000L + i, null);
                }
            }));
            subSelects[n] = statements(sqls, "select", "storage_subscriptions");
            planSelects[n] = statements(sqls, "select", "storage_plans");
            subUpdates[n] = statements(sqls, "update", "storage_subscriptions");
            assertThat(jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                    subscriptions.get(subscriptions.size() - 1))).as("N=%d の加算", n).isEqualTo(10L * n);
        }
        for (int n = 1; n <= 3; n++) {
            System.out.printf("[0206 AC-45c %s] N=%d: SELECT storage_subscriptions=%d, SELECT storage_plans=%d, "
                    + "UPDATE storage_subscriptions=%d%n", label, n, subSelects[n], planSelects[n], subUpdates[n]);
        }
        assertThat(subSelects[1]).as("計測できている（契約を読んでいる）").isPositive();
        assertThat(subSelects[3] - subSelects[2]).as("契約への SELECT の 1 件あたりの増分が一定")
                .isEqualTo(subSelects[2] - subSelects[1]);
        assertThat(planSelects[3] - planSelects[2]).as("プランへの SELECT の 1 件あたりの増分が一定")
                .isEqualTo(planSelects[2] - planSelects[1]);
        assertThat(subUpdates[3] - subUpdates[2]).as("契約の UPDATE の 1 件あたりの増分が一定")
                .isEqualTo(subUpdates[2] - subUpdates[1]);
    }

    private long prepare(StorageScopeType scopeType) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 SQL 回数', '"
                + scopeType.name() + "', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        long scopeId = 9_261_217_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        subscriptions.add(insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                + "file_count, created_at, updated_at) VALUES ('" + scopeType.name() + "', " + scopeId + ", " + planId
                + ", 0, 0, NOW(), NOW())"));
        return scopeId;
    }

    private Long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }

    private static List<String> capture(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.capturedSqls();
        }
    }

    private static long statements(List<String> sqls, String verb, String table) {
        return sqls.stream().map(sql -> sql.toLowerCase(Locale.ROOT).stripLeading())
                .filter(sql -> sql.startsWith(verb) && (sql.contains(" " + table + " ") || sql.contains(" " + table)))
                .filter(sql -> !"update".equals(verb) || sql.startsWith("update " + table))
                .count();
    }
}
