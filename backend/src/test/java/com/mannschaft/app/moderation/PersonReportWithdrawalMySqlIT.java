package com.mannschaft.app.moderation;

import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.moderation.listener.PersonReportWithdrawalListener;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import static org.assertj.core.api.Assertions.*;

/** DDL 統合前の合成表で消去のトランザクション境界を実 MySQL で観測する。 */
class PersonReportWithdrawalMySqlIT {
    @Test void withdrawalClearsBothSidesAndRollsBackWithTheTransaction() {
        try (var mysql = new MySQLContainer<>("mysql:8.0")) {
            mysql.start();
            var ds = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
            var jdbc = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            jdbc.execute("CREATE TABLE person_reports (id BINARY(16) PRIMARY KEY, reporter_user_id BIGINT, target_user_id BIGINT, reason VARCHAR(32), description VARCHAR(1000), status VARCHAR(24), updated_at DATETIME(6))");
            jdbc.execute("CREATE TABLE person_report_history (id BINARY(16) PRIMARY KEY, report_id BINARY(16), actor_user_id BIGINT, action VARCHAR(24), created_at DATETIME(6), updated_at DATETIME(6))");
            jdbc.update("""
                    INSERT INTO person_reports VALUES
                        (UNHEX('00000000000000000000000000000001'), 10, 20, 'OTHER', 'private', 'OPEN', '2020-01-01 00:00:00'),
                        (UNHEX('00000000000000000000000000000002'), 30, 10, 'OTHER', 'private', 'RESOLVED', '2020-01-01 00:00:00')
                    """);
            jdbc.update("""
                    INSERT INTO person_report_history (id, report_id, actor_user_id, action, created_at, updated_at)
                    VALUES (UNHEX('00000000000000000000000000000003'), UNHEX('00000000000000000000000000000002'),
                            10, 'RESOLVED', '2020-01-01 00:00:00', '2020-01-01 00:00:00')
                    """);
            var listener = new PersonReportWithdrawalListener(jdbc);
            tx.executeWithoutResult(s -> { listener.onWithdrawal(new WithdrawalRequestedEvent(10L, "")); s.setRollbackOnly(); });
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_reports WHERE reporter_user_id=10 OR target_user_id=10", Integer.class)).isEqualTo(2);
            tx.executeWithoutResult(s -> {
                jdbc.execute("SET SESSION time_zone = '-04:00'");
                jdbc.execute("SET @withdrawal_start = UTC_TIMESTAMP(6)");
                listener.onWithdrawal(new WithdrawalRequestedEvent(10L, ""));
                jdbc.execute("SET @withdrawal_end = UTC_TIMESTAMP(6)");
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM person_reports
                        WHERE updated_at BETWEEN @withdrawal_start AND @withdrawal_end
                        """, Integer.class)).isEqualTo(2);
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM person_report_history
                        WHERE action = 'WITHDRAWN'
                          AND created_at BETWEEN @withdrawal_start AND @withdrawal_end
                          AND updated_at BETWEEN @withdrawal_start AND @withdrawal_end
                        """, Integer.class)).isEqualTo(1);
            });
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_reports WHERE reporter_user_id IS NOT NULL OR target_user_id IS NOT NULL OR reason IS NOT NULL OR description IS NOT NULL", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_reports WHERE status='WITHDRAWN'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_reports WHERE status='RESOLVED'", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_report_history WHERE actor_user_id IS NOT NULL", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_report_history WHERE action='WITHDRAWN'", Integer.class)).isEqualTo(1);
        }
    }
}
