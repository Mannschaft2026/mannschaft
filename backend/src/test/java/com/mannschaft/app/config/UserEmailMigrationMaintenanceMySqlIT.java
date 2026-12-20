package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.service.UserEmailKeySet;
import com.mannschaft.app.common.EncryptionService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 旧スキーマからの単発移行と、各段階で通常起動を止める条件を確認する。 */
@Testcontainers(disabledWithoutDocker = true)
class UserEmailMigrationMaintenanceMySqlIT {

    @Test
    void maintenanceModesStopBeforeNormalStartupAndAfterSuccessfulCutover() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0")
                .withTmpFs(Map.of("/var/lib/mysql", "rw"))
                .withCommand("--log-bin-trust-function-creators=1")) {
            mysql.start();
            var legacy = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").target("304.20261219152618").load();
            legacy.migrate();
            var current = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").load();
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 11);
            var encryption = new EncryptionService(key, key);
            var emailKeys = new UserEmailKeySet(key, "maintenance-test", key, null, null);
            var strategy = new FlywayRepairConfig();
            try (Connection c = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
                 var sql = c.createStatement()) {
                assertThat(sql.executeUpdate("UPDATE users SET email = 'maintenance-fixture@example.test' WHERE id = 1"))
                        .isEqualTo(1);
                assertThatThrownBy(() -> strategy.flywayMigrationStrategy(encryption, emailKeys, "").migrate(current))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("prepare と cutover");
                assertThat(UserEmailMigration.hasOldColumn(c)).isTrue();
                assertThat(UserEmailMigration.hasKeyMetadata(c)).isFalse();

                assertThatThrownBy(() -> strategy.flywayMigrationStrategy(encryption, emailKeys, "prepare").migrate(current))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("準備が完了");
                assertThat(UserEmailMigration.hasOldColumn(c)).isTrue();
                try (var prepared = sql.executeQuery("SELECT COUNT(*) FROM users WHERE email_ciphertext IS NULL OR email_lookup IS NULL")) {
                    assertThat(prepared.next()).isTrue();
                    assertThat(prepared.getLong(1)).isZero();
                }

                assertThatThrownBy(() -> strategy.flywayMigrationStrategy(encryption, emailKeys, "cutover").migrate(current))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("切替が完了");
                assertThat(UserEmailMigration.hasOldColumn(c)).isFalse();
                try (var cutover = sql.executeQuery("SELECT email_ciphertext FROM users WHERE id = 1")) {
                    assertThat(cutover.next()).isTrue();
                    assertThat(encryption.decrypt(cutover.getString(1))).isEqualTo("maintenance-fixture@example.test");
                }

                for (String phase : new String[] {"prepare", "cutover"}) {
                    assertThatThrownBy(() -> strategy.flywayMigrationStrategy(encryption, emailKeys, phase).migrate(current))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("旧メール列");
                }
                strategy.flywayMigrationStrategy(encryption, emailKeys, "").migrate(current);
            }
        }
    }
}
