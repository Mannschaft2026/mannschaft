package com.mannschaft.app.payment.escrow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static org.assertj.core.api.Assertions.assertThat;

class EscrowRefundWithdrawalPrivacyServiceTest {
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createTables() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TABLE escrow_refund_attempts (
                    id BIGINT PRIMARY KEY, escrow_id BIGINT, actor_user_id BIGINT, operation VARCHAR(32),
                    status VARCHAR(16), session_hash VARCHAR(64), dispatch_started_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE refunds (
                    escrow_refund_attempt_id BIGINT UNIQUE, escrow_transaction_id BIGINT,
                    refunded_by_user_id BIGINT, stripe_refund_id VARCHAR(32), status VARCHAR(12)
                )
                """);
        jdbc.execute("""
                CREATE TABLE escrow_refund_reauthorizations (
                    id BIGINT PRIMARY KEY, escrow_refund_attempt_id BIGINT, actor_user_id BIGINT,
                    stripe_refund_id VARCHAR(100), session_hash VARCHAR(64)
                )
                """);
    }

    @AfterEach
    void shutdown() {
        database.shutdown();
    }

    @Test
    void 同じ成功返金だけ監査の操作者を残して認証情報を消去する() {
        attempt(1, "REFUND", "COMPLETED");
        refund(1, 20, 7, "SUCCEEDED");
        proof(1, 1, 7, "re_1");
        proof(2, 1, 7, "re_1_other");
        proof(3, 1, 8, "re_1");
        proof(4, 1, 7, "RE_1");

        var service = new EscrowRefundWithdrawalPrivacyService(jdbc);
        service.clearSucceededForWithdrawal(7);
        service.clearSucceededForWithdrawal(7);

        assertThat(jdbc.queryForObject("SELECT actor_user_id FROM escrow_refund_attempts WHERE id=1", Long.class)).isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT refunded_by_user_id FROM refunds WHERE escrow_refund_attempt_id=1", Long.class)).isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT session_hash FROM escrow_refund_attempts WHERE id=1", String.class)).isNull();
        assertThat(jdbc.queryForList("SELECT id FROM escrow_refund_reauthorizations ORDER BY id", Long.class))
                .containsExactly(2L, 3L, 4L);
    }

    @Test
    void 結果待ちと対応のない返金を変更しない() {
        attempt(1, "REFUND", "COMPLETED");
        refund(1, 20, 7, "PENDING");
        attempt(2, "REFUND", "RESERVED");
        refund(2, 20, 7, "SUCCEEDED");
        attempt(3, "CANCEL_AUTHORIZATION", "COMPLETED");
        refund(3, 20, 7, "SUCCEEDED");
        attempt(4, "REFUND", "COMPLETED");
        refund(4, 99, 7, "SUCCEEDED");
        attempt(5, "REFUND", "COMPLETED");
        refund(5, 20, 8, "SUCCEEDED");
        attempt(6, "REFUND", "COMPLETED");
        refund(6, 20, 7, "FAILED");
        attempt(7, "REFUND", "COMPLETED");
        attempt(8, "REFUND", "COMPLETED");
        jdbc.update("UPDATE escrow_refund_attempts SET dispatch_started_at=NULL WHERE id=8");
        refund(8, 20, 7, "SUCCEEDED");
        for (long id = 1; id <= 8; id++) proof(id, id, 7, "re_" + id);

        new EscrowRefundWithdrawalPrivacyService(jdbc).clearSucceededForWithdrawal(7);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_attempts WHERE session_hash IS NOT NULL", Long.class))
                .isEqualTo(8L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_reauthorizations", Long.class)).isEqualTo(8L);
    }

    private void attempt(long id, String operation, String status) {
        jdbc.update("""
                INSERT INTO escrow_refund_attempts VALUES (?, 20, 7, ?, ?, 'old-session', CURRENT_TIMESTAMP)
                """, id, operation, status);
    }

    private void refund(long attemptId, long escrowId, long actor, String status) {
        jdbc.update("INSERT INTO refunds VALUES (?, ?, ?, ?, ?)", attemptId, escrowId, actor, "re_" + attemptId, status);
    }

    private void proof(long id, long attemptId, long actor, String refundId) {
        jdbc.update("INSERT INTO escrow_refund_reauthorizations VALUES (?, ?, ?, ?, 'proof-session')", id, attemptId, actor, refundId);
    }
}
