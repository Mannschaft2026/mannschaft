package com.mannschaft.app.auth;

import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.DriverManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 再送・競合・監査失敗時の公開監査を実MySQLで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationAuditIT extends AbstractMySqlIntegrationTest {
    private static final long SCHEDULE = 918340111L;
    private static final String RECORDED = "SHIFT_BUDGET_CONSUMPTION_RECORDED";
    private static final String CANCELLED = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";
    @Autowired private ShiftBudgetPublicationAuditApi api;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private javax.sql.DataSource dataSource;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.junit.jupiter.api.BeforeEach
    void applyReceiptMigration() {
        // 共通MySQL基底はFlyway無効・ddl-auto=create。製品DDLそのものを適用する。
        Long exists = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'shift_budget_publication_audit_receipts'", Long.class);
        if (exists == 0) {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("db/migration/V288.20261208040000__create_shift_budget_publication_audit_receipts.sql"))
                    .execute(dataSource);
        }
    }

    private boolean write(long generation, String type, Long org) {
        return api.recordOnce(SCHEDULE, generation, java.util.UUID.fromString("01800000-0000-7000-8000-000000000003"), type, 918340112L, 918340113L, org, "{\"fixture\":true}");
    }
    private long audits() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE team_id = ? AND event_type IN (?, ?)", Long.class, 918340113L, RECORDED, CANCELLED);
    }
    private long receipts() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", Long.class, SCHEDULE);
    }
    @AfterEach void cleanup() throws Exception {
        try (var c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS audit01_fail");
        }
        jdbc.update("DELETE FROM audit_logs WHERE team_id = ? AND event_type IN (?, ?)", 918340113L, RECORDED, CANCELLED);
        jdbc.update("DELETE FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", SCHEDULE);
    }
    @Test void sameKeyIsWrittenOnceAndOtherKeysRemainIndependent() {
        assertThat(write(1, RECORDED, 11L)).isTrue();
        assertThat(write(1, RECORDED, 11L)).isFalse();
        assertThat(write(1, RECORDED, 12L)).isTrue();
        assertThat(write(1, RECORDED, null)).isTrue();
        assertThat(write(1, RECORDED, null)).isFalse();
        assertThat(write(1, CANCELLED, 11L)).isTrue();
        assertThat(write(2, RECORDED, 11L)).isTrue();
        assertThat(audits()).isEqualTo(5);
        assertThat(receipts()).isEqualTo(5);
        var own = jdbc.queryForMap("SELECT user_id, team_id, organization_id, metadata FROM audit_logs WHERE team_id = ? AND organization_id = ? AND event_type = ? LIMIT 1", 918340113L, 11L, RECORDED);
        assertThat(((Number) own.get("user_id")).longValue()).isEqualTo(918340112L);
        assertThat(((Number) own.get("team_id")).longValue()).isEqualTo(918340113L);
        assertThat(own.get("metadata").toString()).contains("fixture");
    }
    @Test void sameGenerationDistinctExecutionsAreRecordedAndEachRetryIsDeduplicated() {
        var first = java.util.UUID.fromString("01800000-0000-7000-8000-000000000001");
        var second = java.util.UUID.fromString("01800000-0000-7000-8000-000000000002");
        assertThat(api.recordOnce(SCHEDULE, 7, first, RECORDED, 918340112L, 918340113L, 16L, "{}")).isTrue();
        assertThat(api.recordOnce(SCHEDULE, 7, first, RECORDED, 918340112L, 918340113L, 16L, "{}")).isFalse();
        assertThat(api.recordOnce(SCHEDULE, 7, second, RECORDED, 918340112L, 918340113L, 16L, "{}")).isTrue();
        assertThat(api.recordOnce(SCHEDULE, 7, second, RECORDED, 918340112L, 918340113L, 16L, "{}")).isFalse();
        assertThat(audits()).isEqualTo(2);
        assertThat(receipts()).isEqualTo(2);
    }
    @Test void nullExecutionIsRejected() {
        assertThatThrownBy(() -> api.recordOnce(SCHEDULE, 8, null, RECORDED, 918340112L, 918340113L, 16L, "{}"))
                .isInstanceOf(NullPointerException.class);
        assertThat(audits()).isZero();
        assertThat(receipts()).isZero();
    }
    @Test void independentTransactionSurvivesCallerRollback() {
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(write(5, RECORDED, 15L)).isTrue();
            status.setRollbackOnly();
        });
        assertThat(audits()).isEqualTo(1);
        assertThat(receipts()).isEqualTo(1);
    }
    @Test void simultaneousCallsCommitOnlyOneAudit() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var futures = java.util.stream.IntStream.range(0, 8).mapToObj(i -> executor.submit(() -> {
                start.await(); return write(3, RECORDED, 13L);
            })).toList();
            start.countDown();
            int created = 0;
            for (var future : futures) if (future.get(30, TimeUnit.SECONDS)) created++;
            assertThat(created).isEqualTo(1);
            assertThat(audits()).isEqualTo(1);
            assertThat(receipts()).isEqualTo(1);
        }
    }
    @Test void auditFailureRollsBackReceiptAndRetryCanSucceed() throws Exception {
        try (var c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) {
            st.execute("CREATE TRIGGER audit01_fail BEFORE INSERT ON audit_logs FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'audit01 failure'");
        }
        assertThatThrownBy(() -> write(4, RECORDED, 14L)).isInstanceOf(RuntimeException.class);
        assertThat(audits()).isZero();
        assertThat(receipts()).isZero();
        try (var c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) {
            st.execute("DROP TRIGGER audit01_fail");
        }
        assertThat(write(4, RECORDED, 14L)).isTrue();
        assertThat(audits()).isEqualTo(1);
        assertThat(receipts()).isEqualTo(1);
    }
}
