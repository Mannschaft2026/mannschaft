package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.MySQLContainer;

/** 旧 writer の権限と接続を排除する前に DUAL 状態へ進めない。 */
@Testcontainers(disabledWithoutDocker = true)
class UserEmailRotationFenceMySqlIT {
    /** 生きた接続の残存を期待する検査で、既定の待ち上限を待たずに判定するための猶予。 */
    private static final Duration LIVE_SESSION_GRACE = Duration.ofMillis(200);

    /** 切断の片付けを扱う検査で共有する MySQL。主体名は検査ごとに分ける。 */
    @Container
    private static final MySQLContainer<?> SHARED_MYSQL = new MySQLContainer<>("mysql:8.0")
            .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"));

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
                    assertThatThrownBy(() -> UserEmailRotationCoordinator.requireOldWriterStopped(admin,
                            "rotation_old_writer", "%", LIVE_SESSION_GRACE))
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
                    assertThatThrownBy(() -> UserEmailRotationCoordinator.requireOldWriterStopped(admin,
                            "rotation_old_writer", "%", LIVE_SESSION_GRACE))
                            .isInstanceOf(IllegalStateException.class).hasMessageContaining("旧 writer");
                    assertState(s, "SINGLE", 0);
                }
                s.execute("ALTER USER 'rotation_old_writer'@'%' ACCOUNT LOCK");
                UserEmailRotationCoordinator.requireOldWriterStopped(admin, "rotation_old_writer", "%");
                assertState(s, "SINGLE", 0);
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
                assertThatThrownBy(() -> UserEmailRotationCoordinator.requireOldWriterStopped(admin,
                        "email_rotation_old", "%"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("再接続");

                statement.execute("ALTER USER 'email_rotation_old'@'%' ACCOUNT LOCK");
                assertThatThrownBy(() -> DriverManager.getConnection(mysql.getJdbcUrl(),
                        "email_rotation_old", "synthetic-rotation-password"))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("Account is locked");
                UserEmailRotationCoordinator.requireOldWriterStopped(admin, "email_rotation_old", "%");
            }
        }
    }

    /** 判定の開始時に見えていても、待ち上限内に切断される接続は残存接続として扱わない。 */
    @Test
    void oldWriterSessionClosedDuringCheckIsAwaited() throws Exception {
        try (Connection admin = rootConnection(); Statement statement = admin.createStatement()) {
            createSelectOnlyOldPrincipal(statement, "rotation_closing");
            Connection oldSession = oldPrincipalConnection("rotation_closing");
            statement.execute("ALTER USER 'rotation_closing'@'%' ACCOUNT LOCK");
            assertThat(sessionCount(statement, "rotation_closing")).isEqualTo(1);
            CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> {
                try {
                    oldSession.close();
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            }, CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS));
            UserEmailRotationCoordinator.requireOldWriterStopped(admin, "rotation_closing", "%");
            closing.get(10, TimeUnit.SECONDS);
            assertThat(sessionCount(statement, "rotation_closing")).isZero();
        }
    }

    /** 管理者が KILL した旧 writer の接続は、片付けが終わるのを待って通す。 */
    @Test
    void killedOldWriterSessionIsAwaited() throws Exception {
        try (Connection admin = rootConnection(); Statement statement = admin.createStatement()) {
            createSelectOnlyOldPrincipal(statement, "rotation_killed");
            try (Connection oldSession = oldPrincipalConnection("rotation_killed")) {
                statement.execute("ALTER USER 'rotation_killed'@'%' ACCOUNT LOCK");
                long sessionId;
                try (ResultSet rows = oldSession.createStatement().executeQuery("SELECT CONNECTION_ID()")) {
                    rows.next();
                    sessionId = rows.getLong(1);
                }
                statement.execute("KILL CONNECTION " + sessionId);
                UserEmailRotationCoordinator.requireOldWriterStopped(admin, "rotation_killed", "%");
            }
        }
    }

    /** ロック後に拒否されたログインのスレッドが片付け途中で見えても、判定を誤らない（CI で落ちた経路）。 */
    @Test
    void rejectedLoginsOfLockedPrincipalDoNotCountAsRemainingSessions() throws Exception {
        try (Connection admin = rootConnection(); Statement statement = admin.createStatement()) {
            createSelectOnlyOldPrincipal(statement, "rotation_rejected");
            statement.execute("ALTER USER 'rotation_rejected'@'%' ACCOUNT LOCK");
            for (int attempt = 0; attempt < 100; attempt++) {
                assertThatThrownBy(() -> oldPrincipalConnection("rotation_rejected"))
                        .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("Account is locked");
                UserEmailRotationCoordinator.requireOldWriterStopped(admin, "rotation_rejected", "%");
            }
        }
    }

    /** 待ち上限を過ぎても残る旧 writer の接続は、既定の上限でも残存接続として拒否する。 */
    @Test
    void liveOldWriterSessionIsRejectedAfterDefaultGrace() throws Exception {
        try (Connection admin = rootConnection(); Statement statement = admin.createStatement()) {
            createSelectOnlyOldPrincipal(statement, "rotation_live");
            try (Connection oldSession = oldPrincipalConnection("rotation_live")) {
                statement.execute("ALTER USER 'rotation_live'@'%' ACCOUNT LOCK");
                long started = System.nanoTime();
                assertThatThrownBy(() -> UserEmailRotationCoordinator.requireOldWriterStopped(admin,
                        "rotation_live", "%"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("接続が残っています");
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .isGreaterThanOrEqualTo(UserEmailRotationCoordinator.DEFAULT_DISCONNECT_GRACE);
                assertThat(oldSession.isValid(1)).isTrue();
            }
        }
    }

    private static Connection rootConnection() throws Exception {
        return DriverManager.getConnection(SHARED_MYSQL.getJdbcUrl(), "root", SHARED_MYSQL.getPassword());
    }

    private static Connection oldPrincipalConnection(String user) throws Exception {
        return DriverManager.getConnection(SHARED_MYSQL.getJdbcUrl(), user, "synthetic-rotation-password");
    }

    private static void createSelectOnlyOldPrincipal(Statement statement, String user) throws Exception {
        statement.execute("CREATE USER '" + user + "'@'%' IDENTIFIED BY 'synthetic-rotation-password'");
        statement.execute("GRANT SELECT ON " + SHARED_MYSQL.getDatabaseName() + ".* TO '" + user + "'@'%'");
    }

    private static long sessionCount(Statement statement, String user) throws Exception {
        try (ResultSet rows = statement.executeQuery(
                "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER = '" + user + "'")) {
            rows.next();
            return rows.getLong(1);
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
