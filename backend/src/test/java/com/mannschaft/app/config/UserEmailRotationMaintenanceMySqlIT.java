package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.service.UserEmailKeySet;
import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationMaintenance;
import com.mannschaft.app.common.EncryptionService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 専用 MySQL を管理入口から操作し、両方向の昇格と旧値廃止を追う。 */
@Testcontainers(disabledWithoutDocker = true)
class UserEmailRotationMaintenanceMySqlIT {
    @Test
    void bothDirectionsRetainServiceAndCanRecoverWithoutOldKey() throws Exception {
        try (var mysql = new MySQLContainer<>("mysql:8.0")
                .withDatabaseName("email_rotation_maintenance")
                .withCommand("--event-scheduler=OFF", "--partial-revokes=OFF").withTmpFs(Map.of("/var/lib/mysql", "rw"))) {
            mysql.start();
            var admin = new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword());
            byte[] aes = key(1);
            byte[] first = key(2);
            byte[] second = key(3);
            byte[] third = key(4);
            var encryption = new EncryptionService(aes, first);
            var firstPair = new UserEmailKeySet(aes, "first", first, "second", second);
            var secondPair = new UserEmailKeySet(aes, "second", second, "first", first);
            var nextPair = new UserEmailKeySet(aes, "second", second, "third", third);
            var thirdPair = new UserEmailKeySet(aes, "third", third, "second", second);
            prepare(admin, firstPair, encryption);

            var operation = UUID.randomUUID();
            var start = new UserEmailRotationMaintenance(admin, firstPair, encryption);
            assertThatThrownBy(() -> start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("停止");
            execute(admin, "SET GLOBAL offline_mode = ON");
            try (var secondAdmin = admin.getConnection()) {
                assertThatThrownBy(() -> start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("停止");
            }
            assertThatThrownBy(() -> start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("再接続");
            execute(admin, "ALTER USER 'old_mail_writer'@'%' ACCOUNT LOCK");
            assertThatThrownBy(() -> DriverManager.getConnection(mysql.getJdbcUrl(),
                    "old_mail_writer", "synthetic-old-writer-password")).isInstanceOf(java.sql.SQLException.class);

            execute(admin, "CREATE USER 'unknown_rotation_fixture'@'%' IDENTIFIED BY 'synthetic-unknown-principal'");
            assertThatThrownBy(() -> start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("想定外");
            execute(admin, "ALTER USER 'unknown_rotation_fixture'@'%' ACCOUNT LOCK");
            assertThatThrownBy(() -> start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("スキーマ外");
            execute(admin, "REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'new_mail_writer'@'%'");
            grantCurrentWriter(admin, true);
            assertThat(start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%")).isEqualTo(1);
            assertThat(start.begin(operation, 0, "old_mail_writer", "%", "new_mail_writer", "%")).isEqualTo(1);
            assertThatThrownBy(() -> start.begin(UUID.randomUUID(), 0, "old_mail_writer", "%", "new_mail_writer", "%"))
                    .isInstanceOf(IllegalStateException.class);
            verifyStartupAsWriter(admin, firstPair);
            assertThatThrownBy(() -> verifyStartup(admin, firstPair)).isInstanceOf(IllegalStateException.class);
            long promoted = populateAndPromote(start, operation, 1, "second");
            assertThat(promoted).isEqualTo(3);
            verifyStartupAsWriter(admin, secondPair);
            assertThatThrownBy(() -> verifyStartupAsWriter(admin, firstPair)).isInstanceOf(IllegalStateException.class);

            var retire = new UserEmailRotationMaintenance(admin, secondPair, encryption);
            assertThatThrownBy(() -> retire.beginRetirement(operation, 2))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("世代");
            awaitRetention(admin);
            long retiring = retire.beginRetirement(operation, 3);
            assertThat(retiring).isEqualTo(4);
            assertThat(retire.beginRetirement(operation, 3)).isEqualTo(4);
            assertThatThrownBy(() -> verifyStartup(admin, secondPair))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> retire.clearPage(operation, retiring, 1))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
            retire.makeOldNullable(operation, retiring);
            retire.makeOldNullable(operation, retiring);
            assertThatThrownBy(() -> retire.finishRetirement(operation, retiring))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("残っています");

            // 二行目だけの不整合で、先行した一行目の消去と cursor が同時に巻き戻ることを観測する。
            execute(admin, "UPDATE users SET email_lookup = REPEAT('f', 64) WHERE id = 7");
            assertThatThrownBy(() -> retire.clearPage(operation, retiring, 2))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("一致しません");
            var jdbc = new JdbcTemplate(admin);
            assertThat(jdbc.queryForObject("SELECT email_lookup IS NOT NULL FROM users WHERE id = 0", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT last_committed_id IS NULL FROM user_email_rotation_operations "
                    + "WHERE id = UUID_TO_BIN(?)", Boolean.class, operation.toString())).isTrue();
            var oldLookup = new UserEmailLookup(jdbc, firstPair);
            jdbc.update("UPDATE users SET email_lookup = ? WHERE id = 7", oldLookup.key("second@example.test"));

            assertThat(retire.clearPage(operation, retiring, 1).lastId()).isZero();
            assertThat(retire.clearPage(operation, retiring, 1).lastId()).isEqualTo(7);
            assertThat(retire.finishRetirement(operation, retiring)).isEqualTo(5);
            assertThat(retire.finishRetirement(operation, retiring)).isEqualTo(5);
            verifyStartup(admin, new UserEmailKeySet(aes, "second", second, null, null));

            var reverse = new UserEmailRotationMaintenance(admin, nextPair, encryption);
            UUID reverseId = UUID.randomUUID();
            assertThat(reverse.begin(reverseId, 5, "old_mail_writer", "%", "new_mail_writer", "%")).isEqualTo(6);
            assertThat(populateAndPromote(reverse, reverseId, 6, "third")).isEqualTo(8);
            awaitRetention(admin);
            var retireReverse = new UserEmailRotationMaintenance(admin, thirdPair, encryption);
            assertThat(retireReverse.beginRetirement(reverseId, 8)).isEqualTo(9);
            retireReverse.makeOldNullable(reverseId, 9);
            assertThat(retireReverse.clearPage(reverseId, 9, 2).count()).isEqualTo(2);
            assertThat(retireReverse.finishRetirement(reverseId, 9)).isEqualTo(10);
            verifyStartup(admin, new UserEmailKeySet(aes, "third", third, null, null));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email_lookup IS NOT NULL "
                    + "AND email_lookup_next IS NULL", Integer.class)).isEqualTo(2);

            var recovery = new UserEmailRotationMaintenance(admin, thirdPair, encryption);
            UUID abort = UUID.randomUUID();
            assertThat(recovery.begin(abort, 10, "old_mail_writer", "%", "new_mail_writer", "%")).isEqualTo(11);
            assertThat(recovery.backfill(abort, 11, 1).count()).isEqualTo(1);
            execute(admin, "UPDATE users SET email_lookup_next = REPEAT('e', 64) WHERE id = 7");
            assertThat(recovery.beginAbort(abort, 11, "CMP/abort")).isEqualTo(12);
            assertThat(recovery.beginAbort(abort, 11, "CMP/abort")).isEqualTo(12);
            recovery.makeOldNullable(abort, 12);
            assertThat(recovery.clearPage(abort, 12, 2).count()).isEqualTo(2);
            assertThat(recovery.finishRetirement(abort, 12)).isEqualTo(13);
            assertThat(jdbc.queryForObject("SELECT phase FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)",
                    String.class, abort.toString())).isEqualTo("CANCELED");
            verifyStartup(admin, new UserEmailKeySet(aes, "third", third, null, null));

            UUID toCutBack = UUID.randomUUID();
            assertThat(recovery.begin(toCutBack, 13, "old_mail_writer", "%", "new_mail_writer", "%")).isEqualTo(14);
            assertThat(populateAndPromote(recovery, toCutBack, 14, "second", 20)).isEqualTo(16);
            var cutBack = new UserEmailRotationMaintenance(admin, nextPair, encryption);
            Instant restoredRetention = Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.MICROS);
            assertThat(cutBack.cutBack(toCutBack, 16, "third", restoredRetention, "CMP/cut-back")).isEqualTo(17);
            assertThat(cutBack.cutBack(toCutBack, 16, "third", restoredRetention, "CMP/cut-back")).isEqualTo(17);
            verifyStartupAsWriter(admin, thirdPair);
            awaitRetention(admin);
            assertThat(recovery.beginRetirement(toCutBack, 17)).isEqualTo(18);
            recovery.makeOldNullable(toCutBack, 18);
            assertThat(recovery.clearPage(toCutBack, 18, 2).count()).isEqualTo(2);
            assertThat(recovery.finishRetirement(toCutBack, 18)).isEqualTo(19);
            verifyStartup(admin, new UserEmailKeySet(aes, "third", third, null, null));
        }
    }

    private static long populateAndPromote(UserEmailRotationMaintenance maintenance, UUID operation, long dual,
            String target) throws Exception {
        return populateAndPromote(maintenance, operation, dual, target, 3);
    }

    private static long populateAndPromote(UserEmailRotationMaintenance maintenance, UUID operation, long dual,
            String target, int retentionSeconds) throws Exception {
        assertThat(maintenance.backfill(operation, dual, 1).lastId()).isZero();
        assertThat(maintenance.backfill(operation, dual, 1).lastId()).isEqualTo(7);
        assertThat(maintenance.backfill(operation, dual, 1).count()).isZero();
        maintenance.verify(operation, dual, 1, 2);
        maintenance.verify(operation, dual, 1, 2);
        maintenance.makeTargetNotNull(operation, dual);
        maintenance.makeTargetNotNull(operation, dual);
        long verified = maintenance.markVerified(operation, dual);
        assertThat(maintenance.markVerified(operation, dual)).isEqualTo(verified);
        var retention = Instant.now().plusSeconds(retentionSeconds).truncatedTo(ChronoUnit.MICROS);
        assertThatThrownBy(() -> maintenance.promote(operation, verified, target, retention.minusSeconds(retentionSeconds + 10L), "CMP/test"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("期限");
        long promoted = maintenance.promote(operation, verified, target, retention, "CMP/test");
        assertThat(maintenance.promote(operation, verified, target, retention, "CMP/test")).isEqualTo(promoted);
        return promoted;
    }

    private static void awaitRetention(DriverManagerDataSource admin) throws Exception {
        var jdbc = new JdbcTemplate(admin);
        // 専用サーバーの時計を基準にし、保持期限判定を試験コードから迂回しない。
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT retire_after <= UTC_TIMESTAMP(6) "
                + "FROM user_email_rotation_operations WHERE active_key = 1", Boolean.class))) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("保持期限の通過を確認できません");
            Thread.sleep(50);
        }
    }

    private static void verifyStartup(DriverManagerDataSource admin, UserEmailKeySet keys) throws Exception {
        try (Connection connection = admin.getConnection()) {
            UserEmailMigration.verifyKey(connection, keys, false);
        }
    }

    private static void verifyStartupAsWriter(DriverManagerDataSource admin, UserEmailKeySet keys) throws Exception {
        execute(admin, "SET GLOBAL offline_mode = OFF");
        try {
            verifyStartup(new DriverManagerDataSource(admin.getUrl(),
                    "new_mail_writer", "synthetic-new-writer-password"), keys);
        } finally {
            execute(admin, "SET GLOBAL offline_mode = ON");
        }
    }

    private static void prepare(DriverManagerDataSource admin, UserEmailKeySet keySet, EncryptionService encryption)
            throws Exception {
        var resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:db/migration/*__add_user_email_protection_columns.sql");
        assertThat(resources).hasSize(1);
        execute(admin, "CREATE TABLE users (id BIGINT UNSIGNED PRIMARY KEY, email VARCHAR(255))");
        try (Connection connection = admin.getConnection()) {
            ScriptUtils.executeSqlScript(connection, resources[0]);
            UserEmailMigration.verifyKey(connection, keySet, true);
        }
        execute(admin, "ALTER TABLE users MODIFY email_ciphertext TEXT NOT NULL, "
                + "MODIFY email_lookup VARCHAR(64) NOT NULL, ADD UNIQUE INDEX uq_users_email_lookup(email_lookup), "
                + "DROP COLUMN email");
        var jdbc = new JdbcTemplate(admin);
        var lookup = new UserEmailLookup(jdbc, keySet);
        jdbc.update("INSERT INTO users(id, email_ciphertext, email_lookup) VALUES (0, ?, ?), (7, ?, ?)",
                encryption.encrypt("first@example.test"), lookup.key("first@example.test"),
                encryption.encrypt("second@example.test"), lookup.key("second@example.test"));
        execute(admin, "CREATE USER 'old_mail_writer'@'%' IDENTIFIED BY 'synthetic-old-writer-password'");
        execute(admin, "CREATE USER 'new_mail_writer'@'%' IDENTIFIED BY 'synthetic-new-writer-password'");
        try (var connection = admin.getConnection(); var sql = connection.createStatement()) {
            sql.execute("GRANT SELECT ON " + connection.getCatalog() + ".users TO 'old_mail_writer'@'%'");
            sql.execute("ALTER USER IF EXISTS 'root'@'localhost' ACCOUNT LOCK");
            sql.execute("ALTER USER IF EXISTS 'test'@'%' ACCOUNT LOCK");
        }
        grantCurrentWriter(admin, false);
    }

    private static void grantCurrentWriter(DriverManagerDataSource admin, boolean literal) throws Exception {
        try (Connection connection = admin.getConnection(); var sql = connection.createStatement()) {
            String schema = connection.getCatalog();
            String grantSchema = literal ? schema.replace("_", "\\_") : schema;
            sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + (char) 96 + grantSchema + (char) 96
                    + ".* TO 'new_mail_writer'@'%'");
        }
    }

    private static byte[] key(int content) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) content);
        return bytes;
    }

    private static void execute(DriverManagerDataSource admin, String sql) throws Exception {
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
