package com.mannschaft.app.auth.service;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserEmailRotationCliTest {
    private static final UUID OPERATION = UUID.fromString("ce311dfa-d13d-4761-899f-0d2c113ebdae");
    private static final String SCHEMA = "cmp1414_synthetic";
    private static final String PASSWORD_MARKER = "synthetic-db-password";

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private final AtomicInteger sessions = new AtomicInteger();
    private final UserEmailRotationMaintenance maintenance = mock(UserEmailRotationMaintenance.class);
    private final Map<String, String> environment = new HashMap<>(Map.of(
            "MANNSCHAFT_EMAIL_ROTATION_DB_HOST", "127.0.0.1",
            "MANNSCHAFT_EMAIL_ROTATION_DB_PORT", "3306",
            "MANNSCHAFT_EMAIL_ROTATION_DB_SCHEMA", SCHEMA,
            "MANNSCHAFT_EMAIL_ROTATION_DB_USER", "synthetic_maintenance",
            "MANNSCHAFT_EMAIL_ROTATION_DB_PASSWORD", PASSWORD_MARKER,
            "MANNSCHAFT_ENCRYPTION_KEY", key(11),
            "MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID", "synthetic-v1",
            "MANNSCHAFT_USER_EMAIL_LOOKUP_KEY", key(12),
            "MANNSCHAFT_USER_EMAIL_LOOKUP_NEXT_KEY_ID", "synthetic-v2",
            "MANNSCHAFT_USER_EMAIL_LOOKUP_NEXT_KEY", key(13)));

    @Test
    void wrongSchemaOrUnexpectedOperandNeverCreatesMaintenanceSession() {
        String marker = "unexpected-secret@example.test";
        assertThat(run("backfill", "wrong_schema", OPERATION.toString(), "6", "25")).isEqualTo(2);
        assertThat(run("backfill", SCHEMA, OPERATION.toString(), "6", "25", marker)).isEqualTo(2);
        assertThat(sessions.get()).isZero();
        assertThat(errors.toString(StandardCharsets.UTF_8)).doesNotContain(marker, "wrong_schema");
        assertThat(output.size()).isZero();
    }

    @Test
    void dedicatedConnectionConfigurationDoesNotFallBackToApplicationSettings() {
        environment.remove("MANNSCHAFT_EMAIL_ROTATION_DB_PASSWORD");
        environment.put("SPRING_DATASOURCE_PASSWORD", PASSWORD_MARKER);

        assertThat(run("verify", SCHEMA, OPERATION.toString(), "6", "25", "30")).isEqualTo(2);
        assertThat(sessions.get()).isZero();
        assertThat(errors.toString(StandardCharsets.UTF_8)).doesNotContain(PASSWORD_MARKER);
    }

    @Test
    void dispatchesBackfillWithExpectedEpochAndReportsProgressWithoutUserId() throws SQLException {
        long userIdMarker = 85972313L;
        when(maintenance.backfill(OPERATION, 6L, 25))
                .thenReturn(new UserEmailRotationMaintenance.Page(12, userIdMarker, true));

        assertThat(run("backfill", SCHEMA, OPERATION.toString(), "6", "25")).isZero();

        verify(maintenance).backfill(OPERATION, 6L, 25);
        assertThat(sessions.get()).isEqualTo(1);
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("count=12", "hasMore=true")
                .doesNotContain(Long.toString(userIdMarker));
        assertThat(errors.size()).isZero();
    }

    @Test
    void returnsFailureWithoutPrintingDriverErrorOrSecret() throws SQLException {
        String marker = "unexpected-email@example.test";
        when(maintenance.backfill(OPERATION, 6L, 25))
                .thenThrow(new SQLException(PASSWORD_MARKER + " " + marker));

        assertThat(run("backfill", SCHEMA, OPERATION.toString(), "6", "25")).isEqualTo(1);
        assertThat(output.size()).isZero();
        assertThat(errors.toString(StandardCharsets.UTF_8))
                .contains("処理に失敗しました")
                .doesNotContain(PASSWORD_MARKER, marker, "SQLException");
    }

    private int run(String... arguments) {
        return UserEmailRotationCli.run(arguments, environment, new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(errors, true, StandardCharsets.UTF_8), (dataSource, keys, encryption) -> {
                    sessions.incrementAndGet();
                    return maintenance;
                });
    }

    private static String key(int marker) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) marker);
        return Base64.getEncoder().encodeToString(key);
    }
}
