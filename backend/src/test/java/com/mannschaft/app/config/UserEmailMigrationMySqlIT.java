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
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

/** 移行試験専用の MySQL 上で段階移行と検算失敗を確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailMigrationMySqlIT {
    @Test
    void freshStartupMigratesSeedAndRemovesPlaintextColumn() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withCommand("--log-bin-trust-function-creators=1")) {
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
                .withCommand("--log-bin-trust-function-creators=1")) {
            mysql.start();
            byte[] shared = new byte[32];
            byte[] active = new byte[32];
            Arrays.fill(shared, (byte) 7);
            Arrays.fill(active, (byte) 9);
            var old = new com.mannschaft.app.auth.service.UserEmailKeySet(shared, "old", shared, null, null);
            var current = new com.mannschaft.app.auth.service.UserEmailKeySet(shared, "new", active, null, null);
            var encryption = new EncryptionService(shared, shared);
            var flyway = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").load();
            var startup = new FlywayRepairConfig();
            startup.flywayMigrationStrategy(encryption, old, "").migrate(flyway);
            try (var connection = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                 var promote = connection.prepareStatement("UPDATE user_email_key_metadata SET active_slot = 'B', "
                         + "migration_epoch = 5, active_key_id = ?, lookup_key_check = ? WHERE singleton_key = 1")) {
                promote.setString(1, current.currentId());
                promote.setString(2, current.current("users.email.lookup-key-check:v1"));
                assertThat(promote.executeUpdate()).isEqualTo(1);
                assertThatThrownBy(() -> startup.flywayMigrationStrategy(encryption, old, "").migrate(flyway))
                        .isInstanceOf(IllegalStateException.class);
                startup.flywayMigrationStrategy(encryption, current, "").migrate(flyway);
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
