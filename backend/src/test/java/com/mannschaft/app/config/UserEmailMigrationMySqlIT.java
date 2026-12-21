package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.common.EncryptionService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.flywaydb.core.Flyway;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.MySQLContainer;

/** 移行試験専用の MySQL 上で段階移行と検算失敗を確認する。 */
@Testcontainers(disabledWithoutDocker = true)
class UserEmailMigrationMySqlIT {
    @Test
    void freshStartupMigratesSeedAndRemovesPlaintextColumn() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withCommand("--log-bin-trust-function-creators=1")
                .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))) {
            mysql.start();
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 7);
            EncryptionService encryption = new EncryptionService(key, key);
            var emailKeys = new com.mannschaft.app.auth.service.UserEmailKeySet(key, "legacy-shared", key, null, null);
            Flyway flyway = Flyway.configure()
                    .dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").load();
            new FlywayRepairConfig().flywayMigrationStrategy(encryption, emailKeys, "").migrate(flyway);
            try (Connection c = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                 Statement s = c.createStatement();
                 var rows = s.executeQuery("SELECT email_ciphertext FROM users WHERE id = 1")) {
                assertThat(UserEmailMigration.hasOldColumn(c)).isFalse();
                byte[] wrongKey = new byte[32];
                Arrays.fill(wrongKey, (byte) 9);
                assertThatThrownBy(() -> UserEmailMigration.verifyKey(c, new com.mannschaft.app.auth.service.UserEmailKeySet(
                        key, "legacy-shared", wrongKey, null, null), false))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> UserEmailMigration.verifyKey(c, new com.mannschaft.app.auth.service.UserEmailKeySet(
                        key, "wrong-id", key, null, null), false))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(rows.next()).isTrue();
                assertThat(encryption.decrypt(rows.getString(1))).isEqualTo("system@mannschaft.local");
                Flyway observed = org.mockito.Mockito.spy(flyway);
                assertThatThrownBy(() -> new FlywayRepairConfig()
                        .flywayMigrationStrategy(encryption,
                                new com.mannschaft.app.auth.service.UserEmailKeySet(key, "legacy-shared", wrongKey, null, null), "").migrate(observed))
                        .isInstanceOf(IllegalStateException.class);
                org.mockito.Mockito.verify(observed, org.mockito.Mockito.never()).repair();
                org.mockito.Mockito.verify(observed, org.mockito.Mockito.never()).migrate();
                s.executeUpdate("UPDATE user_email_key_metadata SET migration_state = 'DUAL' WHERE singleton_key = 1");
                assertThatThrownBy(() -> UserEmailMigration.verifyKey(c, emailKeys, false))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("未対応");
            }
        }
    }

    @Test
    void singleSlotBAllowsCurrentKeyAloneOnStartup() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))) {
            mysql.start();
            byte[] shared = new byte[32];
            byte[] active = new byte[32];
            Arrays.fill(shared, (byte) 7);
            Arrays.fill(active, (byte) 9);
            var old = new com.mannschaft.app.auth.service.UserEmailKeySet(shared, "old", shared, null, null);
            var current = new com.mannschaft.app.auth.service.UserEmailKeySet(shared, "new", active, null, null);

            try (Connection connection = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                 Statement sql = connection.createStatement()) {
                sql.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, email_ciphertext TEXT NOT NULL, "
                        + "email_lookup VARCHAR(64) UNIQUE, email_lookup_next VARCHAR(64) NOT NULL UNIQUE)");
                sql.execute("CREATE TABLE user_email_key_metadata (singleton_key TINYINT PRIMARY KEY, active_slot CHAR(1), "
                        + "migration_state VARCHAR(16), migration_epoch BIGINT, active_key_id VARCHAR(100), "
                        + "lookup_key_check CHAR(64), pending_key_id VARCHAR(100), pending_key_check CHAR(64))");
                sql.execute("CREATE TABLE user_email_rotation_operations (active_key TINYINT, source_slot CHAR(1), "
                        + "target_slot CHAR(1), phase VARCHAR(32), source_epoch BIGINT, verified_epoch BIGINT, "
                        + "verified_count BIGINT, retire_after DATETIME(6), approval_ref VARCHAR(80), "
                        + "legacy_writer_user VARCHAR(32), legacy_writer_host VARCHAR(255), "
                        + "current_writer_user VARCHAR(32), current_writer_host VARCHAR(255), "
                        + "promoted_epoch BIGINT, rollback_ref VARCHAR(80))");
                try (var metadata = connection.prepareStatement("INSERT INTO user_email_key_metadata VALUES "
                        + "(1, 'B', 'SINGLE', 5, ?, ?, NULL, NULL)")) {
                    metadata.setString(1, current.currentId());
                    metadata.setString(2, current.current("users.email.lookup-key-check:v1"));
                    metadata.executeUpdate();
                }

                assertThatThrownBy(() -> UserEmailMigration.verifyKey(connection, old, false))
                        .isInstanceOf(IllegalStateException.class);
                UserEmailMigration.verifyKey(connection, current, false);

                sql.execute("ALTER TABLE users MODIFY email_lookup_next VARCHAR(64) NULL");
                assertThatThrownBy(() -> UserEmailMigration.verifyKey(connection, current, false))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("NOT NULL");
            }
        }
    }

    @Test
    void prepareVerifyAndCutover() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")) {
            mysql.start();
            try (Connection c = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(255) COLLATE utf8mb4_0900_ai_ci NOT NULL, email_ciphertext TEXT NULL, email_lookup VARCHAR(64) NULL)");
                s.execute("INSERT INTO users (id, email) VALUES (1, 'sample@example.test')");
                byte[] key = new byte[32];
                Arrays.fill(key, (byte) 7);
                EncryptionService encryption = new EncryptionService(key, key);
                var emailKeys = new com.mannschaft.app.auth.service.UserEmailKeySet(key, "legacy-shared", key, null, null);
                UserEmailMigration.run(c, encryption, emailKeys, true, false);
                assertThat(UserEmailMigration.hasOldColumn(c)).isTrue();
                s.execute("UPDATE users SET email = 'changed@example.test' WHERE id = 1");
                assertThatThrownBy(() -> UserEmailMigration.run(c, encryption, emailKeys, false, true))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(UserEmailMigration.hasOldColumn(c)).isTrue();
                UserEmailMigration.run(c, encryption, emailKeys, true, false);
                UserEmailMigration.run(c, encryption, emailKeys, false, true);
                assertThat(UserEmailMigration.hasOldColumn(c)).isFalse();
                try (var rows = s.executeQuery("SELECT email_ciphertext, email_lookup FROM users WHERE id = 1")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(encryption.decrypt(rows.getString(1))).isEqualTo("changed@example.test");
                    assertThat(rows.getString(2)).hasSize(64);
                }
            }
        }
    }
}
