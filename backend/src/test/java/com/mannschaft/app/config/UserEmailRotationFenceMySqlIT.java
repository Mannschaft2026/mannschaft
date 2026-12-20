package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

/** 旧 writer の権限と接続を排除する前に DUAL 状態へ進めない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailRotationFenceMySqlIT {
    @Test
    void oldWriterMustBeExcludedBeforeDualState() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))) {
            mysql.start();
            try (Connection admin = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
                 Statement s = admin.createStatement()) {
                s.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, email_lookup VARCHAR(64) NOT NULL UNIQUE, "
                        + "email_lookup_next VARCHAR(64) NULL UNIQUE)");
                s.execute("CREATE TABLE user_email_key_metadata (singleton_key TINYINT PRIMARY KEY, "
                        + "active_slot CHAR(1) NOT NULL, migration_state VARCHAR(16) NOT NULL, "
                        + "migration_epoch BIGINT NOT NULL, pending_key_id VARCHAR(100), pending_key_check CHAR(64))");
                s.execute("INSERT INTO user_email_key_metadata VALUES (1, 'A', 'SINGLE', 0, NULL, NULL)");
                s.execute("CREATE USER 'rotation_old_writer'@'%' IDENTIFIED BY 'synthetic-test-password'");
                s.execute("GRANT SELECT, INSERT, UPDATE ON " + mysql.getDatabaseName()
                        + ".users TO 'rotation_old_writer'@'%'");
                try (Connection oldWriter = DriverManager.getConnection(mysql.getJdbcUrl(),
                        "rotation_old_writer", "synthetic-test-password")) {
                    try (Statement oldStatement = oldWriter.createStatement()) {
                        oldStatement.executeUpdate("INSERT INTO users (id, email_lookup) VALUES (1, 'old')");
                    }
                    assertThatThrownBy(() -> UserEmailRotationCoordinator.beginDual(admin,
                            "rotation_old_writer", "%", "v2", "a".repeat(64)))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("旧 writer");
                    assertState(s, "SINGLE", 0);
                    s.execute("REVOKE INSERT, UPDATE ON " + mysql.getDatabaseName()
                            + ".users FROM 'rotation_old_writer'@'%'");
                    // 権限拒否と既存接続の残存は別々に確認する。
                    assertThatThrownBy(() -> {
                        try (Statement oldStatement = oldWriter.createStatement()) {
                            oldStatement.executeUpdate("INSERT INTO users (id, email_lookup) VALUES (2, 'old2')");
                        }
                    }).isInstanceOf(java.sql.SQLException.class);
                    assertThatThrownBy(() -> UserEmailRotationCoordinator.beginDual(admin,
                            "rotation_old_writer", "%", "v2", "a".repeat(64)))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("旧 writer");
                    assertState(s, "SINGLE", 0);
                }
                UserEmailRotationCoordinator.beginDual(admin,
                        "rotation_old_writer", "%", "v2", "a".repeat(64));
                assertState(s, "DUAL", 1);
            }
        }
    }

    @Test
    void selectOnlyOldPrincipalStillRequiresAccountLock() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))) {
            mysql.start();
            try (Connection admin = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
                 Statement statement = admin.createStatement()) {
                statement.execute("CREATE USER 'email_rotation_old'@'%' IDENTIFIED BY 'synthetic-rotation-password'");
                statement.execute("GRANT SELECT ON " + mysql.getDatabaseName() + ".* TO 'email_rotation_old'@'%'");
                assertThatThrownBy(() -> UserEmailRotationCoordinator.beginDual(admin,
                        "email_rotation_old", "%", "v2", "a".repeat(64)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("再接続");

                statement.execute("ALTER USER 'email_rotation_old'@'%' ACCOUNT LOCK");
                assertThatThrownBy(() -> DriverManager.getConnection(mysql.getJdbcUrl(),
                        "email_rotation_old", "synthetic-rotation-password"))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("Account is locked");
                assertThatThrownBy(() -> UserEmailRotationCoordinator.beginDual(admin,
                        "email_rotation_old", "%", "v2", "a".repeat(64)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("未実装");
            }
        }
    }

    private static void assertState(Statement s, String expectedState, long expectedEpoch) throws Exception {
        try (var rows = s.executeQuery("SELECT migration_state, migration_epoch FROM user_email_key_metadata "
                + "WHERE singleton_key = 1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo(expectedState);
            assertThat(rows.getLong(2)).isEqualTo(expectedEpoch);
        }
    }
}
