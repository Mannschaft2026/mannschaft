package com.mannschaft.app.payment.escrow;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EscrowRefundWithdrawalPrivacyServiceTest {
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;

    @BeforeEach
    void createTables() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TABLE escrow_refund_attempts (
                    id BINARY(16) PRIMARY KEY, escrow_id BINARY(16), actor_user_id BIGINT, operation VARCHAR(32),
                    status VARCHAR(16), session_hash VARCHAR(64), dispatch_started_at TIMESTAMP,
                    settlement_amount BIGINT, currency VARCHAR(3), reason_detail VARCHAR(500), updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE refunds (
                    escrow_refund_attempt_id BINARY(16) UNIQUE, escrow_transaction_id BINARY(16),
                    refunded_by_user_id BIGINT, stripe_refund_id VARCHAR(32), status VARCHAR(12),
                    amount BIGINT, currency VARCHAR(3), reason_detail VARCHAR(500)
                )
                """);
        jdbc.execute("""
                CREATE TABLE escrow_refund_reauthorizations (
                    id BIGINT PRIMARY KEY, escrow_refund_attempt_id BINARY(16), actor_user_id BIGINT,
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
        assertThat(service.clearForWithdrawal(7)).isFalse();
        assertThat(service.clearForWithdrawal(7)).isFalse();

        assertThat(jdbc.queryForObject("SELECT actor_user_id FROM escrow_refund_attempts WHERE id=?", Long.class, key(1))).isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT refunded_by_user_id FROM refunds WHERE escrow_refund_attempt_id=?", Long.class, key(1))).isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT session_hash FROM escrow_refund_attempts WHERE id=?", String.class, key(1))).isNull();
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
        refund(6, 20, 7, "SUCCEEDED");
        jdbc.update("UPDATE refunds SET amount=199 WHERE escrow_refund_attempt_id=?", key(6));
        attempt(7, "REFUND", "COMPLETED");
        attempt(8, "REFUND", "COMPLETED");
        jdbc.update("UPDATE escrow_refund_attempts SET dispatch_started_at=NULL WHERE id=?", key(8));
        refund(8, 20, 7, "SUCCEEDED");
        for (long id = 1; id <= 8; id++) proof(id, id, 7, "re_" + id);

        assertThat(new EscrowRefundWithdrawalPrivacyService(jdbc).clearForWithdrawal(7)).isFalse();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_attempts WHERE session_hash IS NOT NULL", Long.class))
                .isEqualTo(8L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_reauthorizations", Long.class)).isEqualTo(8L);
    }

    @Test
    void 確定失敗と再認証を匿名化し終えたら退会完了に進める() {
        attempt(1, "REFUND", "COMPLETED");
        refund(1, 20, 7, "FAILED");
        proof(1, 1, 7, "re_1");
        var service = new EscrowRefundWithdrawalPrivacyService(jdbc);

        assertThat(service.clearForWithdrawal(7)).isTrue();
        assertThat(service.clearForWithdrawal(7)).isTrue();
        assertThat(jdbc.queryForObject("SELECT actor_user_id FROM escrow_refund_attempts WHERE id=?", Long.class, key(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT refunded_by_user_id FROM refunds WHERE escrow_refund_attempt_id=?", Long.class, key(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT reason_detail FROM refunds WHERE escrow_refund_attempt_id=?", String.class, key(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT stripe_refund_id FROM refunds WHERE escrow_refund_attempt_id=?", String.class, key(1))).isEqualTo("re_1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_reauthorizations", Long.class)).isZero();
    }

    @Test
    void 未確定のエスクロー返金を管理者による非同期再試行の対象にする() {
        attempt(1, "REFUND", "COMPLETED");
        refund(1, 20, 7, "PENDING");
        var service = new EscrowRefundWithdrawalPrivacyService(jdbc);

        assertThat(service.hasUnresolvedRefunds(7)).isTrue();
        assertThat(service.hasUnresolvedRefunds(8)).isFalse();

        jdbc.update("UPDATE refunds SET status = 'SUCCEEDED' WHERE escrow_refund_attempt_id=?", key(1));
        assertThat(service.hasUnresolvedRefunds(7)).isFalse();
    }

    @Test
    void 返金の消去失敗で試行と再認証の消去をロールバックする() {
        attempt(1, "REFUND", "COMPLETED");
        refund(1, 20, 7, "FAILED");
        proof(1, 1, 7, "re_1");
        jdbc.execute("ALTER TABLE refunds ADD CONSTRAINT test_refund_actor CHECK (refunded_by_user_id IS NOT NULL)");
        var service = new EscrowRefundWithdrawalPrivacyService(jdbc);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database));

        assertThatThrownBy(() -> tx.execute(status -> service.clearForWithdrawal(7)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT actor_user_id FROM escrow_refund_attempts WHERE id=?", Long.class, key(1))).isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT session_hash FROM escrow_refund_attempts WHERE id=?", String.class, key(1))).isEqualTo("old-session");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM escrow_refund_reauthorizations", Long.class)).isEqualTo(1L);
    }

    private byte[] key(long id) {
        return java.nio.ByteBuffer.allocate(16).putLong(0).putLong(id).array();
    }

    private void attempt(long id, String operation, String status) {
        jdbc.update("""
                INSERT INTO escrow_refund_attempts VALUES (?, ?, 7, ?, ?, 'old-session', CURRENT_TIMESTAMP,
                    200, 'JPY', '退会時消去する補足', CURRENT_TIMESTAMP)
                """, key(id), key(20), operation, status);
    }

    private void refund(long attemptId, long escrowId, long actor, String status) {
        jdbc.update("INSERT INTO refunds VALUES (?, ?, ?, ?, ?, 200, 'JPY', '退会時消去する補足')",
                key(attemptId), key(escrowId), actor, "re_" + attemptId, status);
    }

    private void proof(long id, long attemptId, long actor, String refundId) {
        jdbc.update("INSERT INTO escrow_refund_reauthorizations VALUES (?, ?, ?, ?, 'proof-session')", id, key(attemptId), actor, refundId);
    }
}
