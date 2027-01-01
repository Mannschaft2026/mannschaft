package com.mannschaft.app.mail.outbox.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261230-1648 試練 AC-10: 既存の SENT / CANCELLED 行の payload_json を NULL にする Flyway migration の番人。
 *
 * <p>送信済み・取消済みのメールは再送しないので、本文の秘密（再設定 URL・OTP・ZIP パスワード等）を持ち続ける理由が無い。
 * 新仕様（送信成功・cancel で NULL）の施行前に溜まった行を migration で一掃する。</p>
 *
 * <h2>対象 migration の特定</h2>
 * <p>採番は出陣で決まるため、{@code db/migration} から「{@code email_outbox} の {@code payload_json} を NULL にし、
 * SENT を条件に含む」SQL を探して対象とする（見つからなければ未実装＝赤）。その直前の版まで適用して既存行を置き、
 * 残りを適用してから状態を検査する。</p>
 *
 * <p>方針: Spring を起動せず専用の Testcontainers MySQL 8.0 に {@link Flyway} を Java API で直接実行する
 * （{@code FlywayExistingDataSharedSetNullFkMigrationTest} と同じ型）。Docker 未起動環境では {@code @EnabledIf} でスキップ。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.mail.outbox.migration.FlywayEmailOutboxPayloadPurgeMigrationTest#isDockerAvailable")
@DisplayName("CMP-261230-1648 AC-10: 既存の SENT / CANCELLED 行の payload を消す migration")
class FlywayEmailOutboxPayloadPurgeMigrationTest {

    /** 対象 migration の本文の目印（payload_json を NULL にし、SENT を条件に含む UPDATE email_outbox）。 */
    private static final Pattern TARGET_SQL = Pattern.compile(
            "(?is)UPDATE\\s+email_outbox\\s+SET\\s+payload_json\\s*=\\s*NULL.*'SENT'");
    private static final Pattern VERSIONED = Pattern.compile("^V([0-9._]+)__.*\\.sql$");

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_email_outbox_purge")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    void startContainer() {
        MYSQL.start();
    }

    @AfterAll
    void stopContainer() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("既存行を持つ DB に適用すると SENT / CANCELLED の payload だけが NULL になり、他の状態は保持される")
    void SENTとCANCELLEDのpayloadだけを消す() throws Exception {
        List<MigrationVersion> versions = new ArrayList<>();
        MigrationVersion target = null;
        for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/*.sql")) {
            Matcher m = VERSIONED.matcher(r.getFilename() == null ? "" : r.getFilename());
            if (!m.matches()) {
                continue;
            }
            MigrationVersion v = MigrationVersion.fromVersion(m.group(1));
            versions.add(v);
            if (TARGET_SQL.matcher(r.getContentAsString(StandardCharsets.UTF_8)).find()) {
                assertThat(target).as("対象 migration は 1 本だけ").isNull();
                target = v;
            }
        }
        assertThat(target).as("既存の SENT / CANCELLED 行の payload_json を NULL にする migration が無い（未実装）")
                .isNotNull();
        final MigrationVersion purgeVersion = target;
        MigrationVersion pre = versions.stream()
                .filter(v -> v.compareTo(purgeVersion) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow();

        MigrateResult preResult = flyway(pre).migrate();
        assertThat(preResult.success).as("直前の版 " + pre + " までの適用が成功").isTrue();

        Map<String, UUID> rows = new LinkedHashMap<>();
        try (Connection c = conn()) {
            for (String status : List.of("SENT", "CANCELLED", "PENDING", "SENDING", "DEAD_LETTER", "FAILED")) {
                rows.put(status, insertRow(c, status));
            }
        }

        MigrateResult rest = flyway(null).migrate();
        assertThat(rest.success).as("対象 migration を含む残りの適用が成功").isTrue();

        try (Connection c = conn()) {
            assertThat(payloadIsNull(c, rows.get("SENT"))).as("SENT は NULL").isTrue();
            assertThat(payloadIsNull(c, rows.get("CANCELLED"))).as("CANCELLED は NULL").isTrue();
            for (String kept : List.of("PENDING", "SENDING", "DEAD_LETTER", "FAILED")) {
                assertThat(payloadIsNull(c, rows.get(kept))).as(kept + " は再送・調査のため保持").isFalse();
            }
            assertThat(statusOf(c, rows.get("SENT"))).as("状態は変えない").isEqualTo("SENT");
        }
    }

    // ── helpers ────────────────────────────────────────────────

    private Flyway flyway(MigrationVersion targetVersion) {
        var config = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .outOfOrder(false);
        if (targetVersion != null) {
            config = config.target(targetVersion);
        }
        return config.load();
    }

    private Connection conn() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private UUID insertRow(Connection c, String status) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO email_outbox
                    (id, template_kind, locale, to_address, to_address_hash, payload_json,
                     source_domain, idempotency_key, status, retry_count, next_attempt_at)
                VALUES (?, 'PASSWORD_RESET', 'ja', ?, ?, ?, 'auth', ?, ?, 0, NOW(3))
                """)) {
            ps.setBytes(1, bytes(id));
            ps.setBytes(2, "encrypted-address".getBytes(StandardCharsets.UTF_8));
            ps.setBytes(3, new byte[32]);
            ps.setBytes(4, "encrypted-payload-with-reset-url".getBytes(StandardCharsets.UTF_8));
            ps.setString(5, id.toString().replace("-", ""));
            ps.setString(6, status);
            ps.executeUpdate();
        }
        return id;
    }

    private boolean payloadIsNull(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT payload_json IS NULL FROM email_outbox WHERE id = ?")) {
            ps.setBytes(1, bytes(id));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("行が残っている").isTrue();
                return rs.getBoolean(1);
            }
        }
    }

    private String statusOf(Connection c, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT status FROM email_outbox WHERE id = ?")) {
            ps.setBytes(1, bytes(id));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private static byte[] bytes(UUID id) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(id.getMostSignificantBits());
        bb.putLong(id.getLeastSignificantBits());
        return bb.array();
    }
}
