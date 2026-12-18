package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261217-0206 試練（第 1 陣・Service）: 契約行のロックの入口（exists → 自動作成 → findForUpdate → refresh）の取引の
 * 振る舞い（実 MySQL）。AC-11・30・31・40。
 *
 * <p>本クラスに {@code @Transactional} は付けない。試す取引は {@link TransactionTemplate} で明示し、コミット・ロールバックの
 * 結果を別の接続（{@link JdbcTemplate}）で観測する。作った行は {@link #cleanUp()} で消す。個人の既定プランは自動作成が引くので
 * 無ければ用意する（本番は V9.069 のシード。他の IT と同じく残す）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 契約行のロックの入口は自動作成・ロールバック・同じ取引の連続更新で使用量を失わない")
class StorageQuotaSubscriptionLockIT extends AbstractMySqlIntegrationTest {

    private static final String SCOPE = "PERSONAL";
    private static final String REFERENCE_TYPE = "storage_quota_0206_lock_it";

    @Autowired private StorageQuotaService quotaService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> planIds = new ArrayList<>();
    private long scopeId;

    @BeforeEach
    void setUp() {
        scopeId = 9_261_217_100_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        ensureDefaultPersonalPlan();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE l FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.scope_type = ? AND s.scope_id = ?", SCOPE, scopeId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?", SCOPE, scopeId);
        for (Long planId : planIds) {
            jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        }
    }

    private long defaultPersonalPlanId() {
        return jdbc.queryForObject("SELECT id FROM storage_plans WHERE scope_level = ? AND is_default = TRUE "
                + "AND deleted_at IS NULL ORDER BY id LIMIT 1", Long.class, SCOPE);
    }

    private void ensureDefaultPersonalPlan() {
        Integer defaults = jdbc.queryForObject("SELECT COUNT(*) FROM storage_plans WHERE scope_level = ? "
                + "AND is_default = TRUE AND deleted_at IS NULL", Integer.class, SCOPE);
        if (defaults == null || defaults == 0) {
            insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                    + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('フリー（個人）', '"
                    + SCOPE + "', 1073741824, 1073741824, 0, NULL, TRUE, 1, NOW(), NOW())");
        }
    }

    private long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }

    /** 既存の契約（超過課金なし・基本容量 1,000,000・使用量 0）を置く。 */
    private void prepareExisting() {
        long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 ロック入口', '" + SCOPE
                + "', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        planIds.add(planId);
        insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, created_at, "
                + "updated_at) VALUES ('" + SCOPE + "', " + scopeId + ", " + planId + ", 0, 0, NOW(), NOW())");
    }

    private int subscriptionRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?",
                Integer.class, SCOPE, scopeId);
    }

    private Map<String, Object> subscriptionRow() {
        return jdbc.queryForMap("SELECT plan_id, used_bytes, file_count FROM storage_subscriptions "
                + "WHERE scope_type = ? AND scope_id = ?", SCOPE, scopeId);
    }

    private List<Long> logAfters() {
        return jdbc.queryForList("SELECT l.after_bytes FROM storage_usage_logs l JOIN storage_subscriptions s "
                + "ON s.id = l.subscription_id WHERE s.scope_type = ? AND s.scope_id = ? ORDER BY l.id", Long.class,
                SCOPE, scopeId);
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    private void recordUploadWithinQuota(long bytes, long referenceId) {
        quotaService.recordUploadWithinQuota(StorageScopeType.PERSONAL, scopeId, bytes, StorageFeatureType.CMS,
                REFERENCE_TYPE, referenceId, null);
    }

    // ───────────────────────── AC-11 ─────────────────────────

    @Test
    @DisplayName("AC-11 契約の無いスコープへの単発 within-quota は、既定プランで契約を作り、ロック待ちの時間切れを起こさずに加算する")
    void AC11_契約の無いスコープへの単発withinQuotaは既定プランで契約を作って加算する() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 外側の取引の中で呼ぶ（自動作成は REQUIRES_NEW。外側が一意索引の隙間ロックを握っていると時間切れになる）
            Future<?> attempt = pool.submit(() -> tx().executeWithoutResult(s -> recordUploadWithinQuota(70L, 11L)));
            // innodb_lock_wait_timeout（既定 50 秒）より十分短い時間で終わること
            attempt.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(subscriptionRows()).isEqualTo(1);
        Map<String, Object> row = subscriptionRow();
        assertThat(((Number) row.get("plan_id")).longValue()).as("既定プラン").isEqualTo(defaultPersonalPlanId());
        assertThat(((Number) row.get("used_bytes")).longValue()).isEqualTo(70L);
        assertThat(((Number) row.get("file_count")).intValue()).isEqualTo(1);
        assertThat(logAfters()).containsExactly(70L);
    }

    // ───────────────────────── AC-30 ─────────────────────────

    @Test
    @DisplayName("AC-30 within-quota で加算した後、同じ取引で例外が起きれば used・count・ログがすべて巻き戻る")
    void AC30_withinQuotaの後に同じ取引で例外が起きれば使用量もログも巻き戻る() {
        prepareExisting();

        assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
            recordUploadWithinQuota(40L, 30L);
            throw new IllegalStateException("後続の処理の失敗");
        })).isInstanceOf(IllegalStateException.class).hasMessage("後続の処理の失敗");

        Map<String, Object> row = subscriptionRow();
        assertThat(((Number) row.get("used_bytes")).longValue()).isZero();
        assertThat(((Number) row.get("file_count")).intValue()).isZero();
        assertThat(logAfters()).isEmpty();
    }

    // ───────────────────────── AC-31 ─────────────────────────

    /** AC-31 で回す加算の入口。 */
    enum UploadEntry { RECORD_UPLOAD, BULK_WITHIN_QUOTA, SINGLE_WITHIN_QUOTA }

    @ParameterizedTest(name = "AC-31 {0}")
    @EnumSource(UploadEntry.class)
    @DisplayName("AC-31 自動作成の後に外側の取引がロールバックしても、契約は残り used=0・count=0・ログ 0 行")
    void AC31_自動作成の後に外側の取引がロールバックしても契約は残る(UploadEntry entry) {
        assertThatThrownBy(() -> tx().executeWithoutResult(s -> {
            switch (entry) {
                case RECORD_UPLOAD -> quotaService.recordUpload(StorageScopeType.PERSONAL, scopeId, 40L,
                        StorageFeatureType.CMS, REFERENCE_TYPE, 31L, null);
                case BULK_WITHIN_QUOTA -> quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL, scopeId,
                        List.of(new StorageQuotaService.UploadUsage(31L, 40L)), StorageFeatureType.CMS,
                        REFERENCE_TYPE, null);
                case SINGLE_WITHIN_QUOTA -> recordUploadWithinQuota(40L, 31L);
            }
            throw new IllegalStateException("外側の取引の失敗");
        })).isInstanceOf(IllegalStateException.class).hasMessage("外側の取引の失敗");

        assertThat(subscriptionRows()).as("自動作成した契約は残る（REQUIRES_NEW）").isEqualTo(1);
        Map<String, Object> row = subscriptionRow();
        assertThat(((Number) row.get("plan_id")).longValue()).isEqualTo(defaultPersonalPlanId());
        assertThat(((Number) row.get("used_bytes")).longValue()).isZero();
        assertThat(((Number) row.get("file_count")).intValue()).isZero();
        assertThat(logAfters()).isEmpty();
    }

    // ───────────────────────── AC-40 ─────────────────────────

    /** AC-40 の契約の状態。 */
    enum SubscriptionState { EXISTING, AUTO_CREATED }

    @ParameterizedTest(name = "AC-40 {0}")
    @EnumSource(SubscriptionState.class)
    @DisplayName("AC-40 同じ取引で同じ契約に +40・+60・-20 を順に実行すると used=80・count=1・ログの after は 40→100→80")
    void AC40_同じ取引の連続した増減はすべて反映される(SubscriptionState state) {
        if (state == SubscriptionState.EXISTING) {
            prepareExisting();
        }

        tx().executeWithoutResult(s -> {
            quotaService.recordUpload(StorageScopeType.PERSONAL, scopeId, 40L, StorageFeatureType.CMS,
                    REFERENCE_TYPE, 401L, null);
            quotaService.recordUpload(StorageScopeType.PERSONAL, scopeId, 60L, StorageFeatureType.CMS,
                    REFERENCE_TYPE, 402L, null);
            quotaService.recordDeletion(StorageScopeType.PERSONAL, scopeId, 20L, StorageFeatureType.CMS,
                    REFERENCE_TYPE, 401L, null);
        });

        assertThat(subscriptionRows()).isEqualTo(1);
        Map<String, Object> row = subscriptionRow();
        assertThat(((Number) row.get("used_bytes")).longValue()).isEqualTo(80L);
        assertThat(((Number) row.get("file_count")).intValue()).isEqualTo(1);
        assertThat(logAfters()).containsExactly(40L, 100L, 80L);
    }
}
