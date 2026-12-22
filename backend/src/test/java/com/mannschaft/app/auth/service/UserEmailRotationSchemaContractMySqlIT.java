package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

/** 合成専用DBで実際の MySQL 列・index 定義を検査する。 */
@EnabledIf("dockerAvailable")
class UserEmailRotationSchemaContractMySqlIT {
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("email_schema_contract").withUsername("test").withPassword("test");
    static { if (dockerAvailable()) MYSQL.start(); }
    static boolean dockerAvailable() {
        try { return DockerClientFactory.instance().isDockerAvailable(); }
        catch (Exception e) { return false; }
    }
    @AfterAll static void stopContainer() { MYSQL.stop(); }

    @Test void acceptsNonNullAndFullSingleColumnUnique() throws Exception {
        try (Connection c = connection()) {
            createUsers(c, "email_lookup_next VARCHAR(64) NOT NULL, UNIQUE KEY uq_next (email_lookup_next)");
            assertThatCode(() -> UserEmailRotationSchemaCheck.requireNextConstraint(c)).doesNotThrowAnyException();
        }
    }

    @Test void rejectsNullableNextColumn() throws Exception {
        try (Connection c = connection()) {
            createUsers(c, "email_lookup_next VARCHAR(64) NULL, UNIQUE KEY uq_next (email_lookup_next)");
            assertThatThrownBy(() -> UserEmailRotationSchemaCheck.requireNextConstraint(c))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("NOT NULL");
        }
    }

    @Test void rejectsAbsentUnique() throws Exception {
        try (Connection c = connection()) {
            createUsers(c, "email_lookup_next VARCHAR(64) NOT NULL");
            assertThatThrownBy(() -> UserEmailRotationSchemaCheck.requireNextConstraint(c))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("UNIQUE");
        }
    }

    @Test void rejectsCompositeUnique() throws Exception {
        try (Connection c = connection()) {
            createUsers(c, "email_lookup_next VARCHAR(64) NOT NULL, discriminator INT NOT NULL, "
                    + "UNIQUE KEY uq_next (email_lookup_next, discriminator)");
            assertThatThrownBy(() -> UserEmailRotationSchemaCheck.requireNextConstraint(c))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("UNIQUE");
        }
    }

    @Test void rejectsPrefixUnique() throws Exception {
        try (Connection c = connection()) {
            createUsers(c, "email_lookup_next VARCHAR(64) NOT NULL, UNIQUE KEY uq_next (email_lookup_next(16))");
            assertThatThrownBy(() -> UserEmailRotationSchemaCheck.requireNextConstraint(c))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("UNIQUE");
        }
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
    private static void createUsers(Connection c, String columns) throws Exception {
        try (var s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS users");
            s.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, " + columns + ")");
        }
    }
}
